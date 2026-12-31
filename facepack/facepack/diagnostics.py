"""Diagnostics & offline recognition debugging utilities for .facepack databases."""

import os
from typing import Any, Dict, List, Tuple

import numpy as np

from .preprocess import load_normalized_rgb, pil_to_bgr, select_primary_face, smart_resize
from .schema import load_pack


def inspect_pack(pack_path: str) -> Dict[str, Any]:
    meta, ents, embs = load_pack(pack_path)
    quals = [e["quality"] for e in embs.values()]
    return {
        "file": pack_path,
        "size_bytes": os.path.getsize(pack_path),
        "meta": {k: v for k, v in meta.items() if k != "schema_def"},
        "entities": len(ents),
        "embeddings": len(embs),
        "quality_min": round(min(quals), 4) if quals else None,
        "quality_median": round(float(np.median(quals)), 4) if quals else None,
        "quality_max": round(max(quals), 4) if quals else None,
    }


def verify_imposter_separation(pack_path: str, top_k: int = 10) -> Dict[str, Any]:
    """Compute pairwise cross-entity cosine similarity statistics to detect duplicate faces & tune thresholds."""
    meta, ents, embs = load_pack(pack_path)
    if len(embs) < 2:
        return {"embeddings": len(embs), "note": "Need at least 2 embeddings for pairwise verification"}

    dim = int(meta.get("embedding_dim", "512"))
    expected_bytes = dim * 4
    emb_list = []
    vecs = []
    for e in embs.values():
        raw_v = e["vector"]
        if len(raw_v) != expected_bytes:
            continue
        arr = np.frombuffer(raw_v, dtype="<f4")
        if not np.all(np.isfinite(arr)):
            continue
        emb_list.append(e)
        vecs.append(arr)
    if len(emb_list) < 2:
        return {"embeddings": len(emb_list), "note": "Need at least 2 valid embeddings for pairwise verification"}

    eids = [e["entity_id"] for e in emb_list]
    mat = np.stack(vecs)
    norms = np.linalg.norm(mat, axis=1, keepdims=True)
    mat = mat / np.clip(norms, 1e-8, None)

    sim = mat @ mat.T
    iu, ju = np.triu_indices(len(eids), k=1)
    # Exclude same-entity pairs (multi-photo enrollment)
    cross_mask = np.array([eids[i] != eids[j] for i, j in zip(iu, ju)], dtype=bool)
    iu_c, ju_c = iu[cross_mask], ju[cross_mask]
    scores = sim[iu_c, ju_c]
    if scores.size == 0:
        return {"embeddings": len(embs), "note": "All embeddings belong to one entity"}

    top_idx = np.argsort(scores)[-top_k:][::-1]
    closest: List[Dict[str, Any]] = []
    for k in top_idx:
        a, b = eids[iu_c[k]], eids[ju_c[k]]
        closest.append(
            {
                "entity_a": a,
                "name_a": ents[a]["display_name"],
                "entity_b": b,
                "name_b": ents[b]["display_name"],
                "cosine": round(float(scores[k]), 4),
            }
        )

    return {
        "pack_id": meta.get("pack_id"),
        "embeddings": len(embs),
        "cross_pairs": int(scores.size),
        "median": round(float(np.median(scores)), 4),
        "p99": round(float(np.percentile(scores, 99)), 4),
        "p99_9": round(float(np.percentile(scores, 99.9)), 4),
        "max": round(float(np.max(scores)), 4),
        "closest_pairs": closest,
    }


def test_match_image(pack_path: str, image_path: str, top_k: int = 5) -> List[Tuple[str, str, float]]:
    """Run an offline Top-K recognition query against a .facepack using the exact mobile model."""
    import inspireface as isf

    meta, ents, embs = load_pack(pack_path)
    model_name = meta.get("model_name", "Pikachu")
    if not isf.launch(model_name):
        raise RuntimeError(f"Failed to launch InspireFace model: {model_name}")
    session = isf.InspireFaceSession(isf.HF_ENABLE_FACE_RECOGNITION, isf.HF_DETECT_MODE_ALWAYS_DETECT, max_detect_num=5)

    pil_img = smart_resize(load_normalized_rgb(image_path), min_side=320, max_side=1280)
    bgr = pil_to_bgr(pil_img)
    faces = session.face_detection(bgr)
    if not faces:
        return []
    best = select_primary_face(faces)
    query = np.asarray(session.face_feature_extract(bgr, best), dtype="<f4")
    query = query / max(float(np.linalg.norm(query)), 1e-8)

    if not embs:
        return []
    dim = int(meta.get("embedding_dim", "512"))
    expected_bytes = dim * 4
    emb_list = []
    vecs = []
    for e in embs.values():
        raw_v = e["vector"]
        if len(raw_v) != expected_bytes:
            continue
        arr = np.frombuffer(raw_v, dtype="<f4")
        if not np.all(np.isfinite(arr)):
            continue
        emb_list.append(e)
        vecs.append(arr)
    if not emb_list:
        return []
    mat = np.stack(vecs)
    mat = mat / np.clip(np.linalg.norm(mat, axis=1, keepdims=True), 1e-8, None)
    dots = mat @ query

    # Best score per entity
    best_per_entity: Dict[str, float] = {}
    for e, s in zip(emb_list, dots):
        eid = e["entity_id"]
        fs = float(s)
        if eid not in best_per_entity or fs > best_per_entity[eid]:
            best_per_entity[eid] = fs

    ranked = sorted(best_per_entity.items(), key=lambda kv: kv[1], reverse=True)[:top_k]
    return [(eid, ents[eid]["display_name"], round(score, 4)) for eid, score in ranked]
