"""Universal .facepack builder supporting JSON, CSV, or folder-per-person datasets."""

import csv
import datetime as dt
import json
import os
import time
from typing import Any, Dict, List, Optional, Tuple

import numpy as np

from . import (
    DEFAULT_EMBEDDING_DIM,
    DEFAULT_MODEL_ID,
    DEFAULT_MODEL_NAME,
    DEFAULT_THRESHOLD,
    FORMAT_VERSION,
)
from .preprocess import (
    IMAGE_EXTENSIONS,
    apply_gentle_clahe,
    bgr_to_pil,
    load_normalized_rgb,
    make_face_avatar_webp,
    pil_to_bgr,
    select_primary_face,
    smart_resize,
)
from .schema import (
    RESERVED_PHOTO_KEYS,
    clean_str,
    compute_entity_hash,
    infer_schema_def,
    init_pack_db,
    load_pack,
    sha256_file,
)


def _load_records_from_json(path: str) -> List[Dict[str, Any]]:
    with open(path, "r", encoding="utf-8") as f:
        raw = json.load(f)
    if isinstance(raw, list):
        return raw
    if isinstance(raw, dict):
        return list(raw.values())
    raise ValueError(f"Unsupported JSON root type in {path}")


def _load_records_from_csv(path: str) -> List[Dict[str, Any]]:
    with open(path, "r", encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f))


def _load_records_from_folder(photos_dir: str) -> List[Dict[str, Any]]:
    """Zero-config folder mode: photos/<person_id>/*.jpg OR photos/<person_name>.jpg."""
    records: List[Dict[str, Any]] = []
    entries = sorted(os.listdir(photos_dir))
    for entry in entries:
        full = os.path.join(photos_dir, entry)
        if os.path.isdir(full):
            imgs = [
                os.path.join(entry, fn)
                for fn in sorted(os.listdir(full))
                if os.path.splitext(fn)[1].lower() in IMAGE_EXTENSIONS
            ]
            if imgs:
                records.append({"id": entry, "name": entry, "photo_files": imgs})
        elif os.path.isfile(full) and os.path.splitext(entry)[1].lower() in IMAGE_EXTENSIONS:
            stem = os.path.splitext(entry)[0]
            records.append({"id": stem, "name": stem, "photo_files": [entry]})
    return records


def _extract_photo_list(rec: Dict[str, Any], photo_col: Optional[str]) -> List[str]:
    candidates = [photo_col] if photo_col else ["photo_files", "photos", "photo_file", "photo", "image", "images"]
    for key in candidates:
        if not key or key not in rec:
            continue
        val = rec[key]
        if isinstance(val, list):
            return [str(x).strip() for x in val if clean_str(x)]
        s = clean_str(val)
        if s:
            # Support semicolon or pipe separated multi-photo paths in CSV
            sep = ";" if ";" in s else ("|" if "|" in s else None)
            return [p.strip() for p in s.split(sep) if p.strip()] if sep else [s]
    return []


SENSITIVE_DROP_KEYS = {
    "password", "passwd", "pin_code", "push_token", "device_id", "user_agent",
    "secret", "token", "access_token", "refresh_token", "api_key",
    "passport_copy_path", "invoice_copy_path", "flight_ticket_copy_path",
    "documents_path", "invoice_student_path", "invoice_agency_path",
}


def _collect_allowed_keys_for_type(schema_def: Dict[str, Any], entity_type: Optional[str]) -> Optional[set]:
    """Return whitelisted field keys declared by schema_def (strictly excluding raw DB dumps)."""
    et_map = schema_def.get("entity_types") or {}
    cfg = et_map.get(entity_type) if (entity_type and entity_type in et_map) else schema_def
    allowed = set()
    for list_key in ("highlight_fields", "summary_fields"):
        for item in cfg.get(list_key) or []:
            if isinstance(item, dict) and item.get("key"):
                allowed.add(item["key"])
    for sec in cfg.get("sections") or []:
        for item in sec.get("fields") or []:
            if isinstance(item, dict) and item.get("key"):
                allowed.add(item["key"])
    for k in cfg.get("tag_keys") or []:
        allowed.add(k)
    for k in (schema_def.get("primary_label"), schema_def.get("secondary_label")):
        if k:
            allowed.add(k)
    return allowed if allowed else None


def _build_tags_str(rec: Dict[str, Any], schema_def: Dict[str, Any], entity_type: Optional[str]) -> Optional[str]:
    if clean_str(rec.get("tags")):
        return clean_str(rec.get("tags"))
    et_map = schema_def.get("entity_types") or {}
    cfg = et_map.get(entity_type) if (entity_type and entity_type in et_map) else schema_def
    tag_keys = cfg.get("tag_keys") or [f.get("key") for f in (cfg.get("highlight_fields") or []) if isinstance(f, dict)]
    vals = []
    for k in tag_keys[:3]:
        v = clean_str(rec.get(k))
        if v and v not in vals:
            vals.append(v)
    return "|".join(vals) if vals else None


def _resolve_field(rec: Dict[str, Any], preferred: Optional[str], fallbacks: Tuple[str, ...]) -> Optional[str]:
    if preferred and clean_str(rec.get(preferred)):
        return clean_str(rec.get(preferred))
    for k in fallbacks:
        v = clean_str(rec.get(k))
        if v:
            return v
    return None


def build_facepack(
    *,
    manifest_path: Optional[str],
    photos_dir: str,
    output_path: str,
    pack_id: str = "custom_roster",
    pack_name: str = "Custom Roster",
    description: str = "",
    schema_path: Optional[str] = None,
    id_col: Optional[str] = None,
    name_col: Optional[str] = None,
    subtitle_col: Optional[str] = None,
    status_col: Optional[str] = None,
    photo_col: Optional[str] = None,
    base_pack: Optional[str] = None,
    revision: Optional[int] = None,
    model_name: str = DEFAULT_MODEL_NAME,
    model_id: str = DEFAULT_MODEL_ID,
    threshold: float = DEFAULT_THRESHOLD,
    avatar_size: int = 160,
    include_avatars: bool = True,
    normalize_lighting: bool = False,
    min_det_conf: float = 0.40,
    report_path: Optional[str] = None,
) -> Dict[str, Any]:
    """Build a self-contained .facepack SQLite database with incremental embedding cache."""
    import inspireface as isf

    t0 = time.time()
    if manifest_path:
        ext = os.path.splitext(manifest_path)[1].lower()
        records = _load_records_from_csv(manifest_path) if ext == ".csv" else _load_records_from_json(manifest_path)
    else:
        records = _load_records_from_folder(photos_dir)

    if not records:
        raise ValueError("No records found to build .facepack")

    base_meta: Dict[str, str] = {}
    base_entities: Dict[str, Dict[str, Any]] = {}
    base_embeddings: Dict[str, Dict[str, Any]] = {}
    if base_pack and os.path.isfile(base_pack):
        base_meta, base_entities, base_embeddings = load_pack(base_pack)
        if base_meta.get("model_id") and base_meta["model_id"] != model_id:
            print(f"! Base pack model_id={base_meta['model_id']} != {model_id}; rebuilding embeddings from scratch")
            base_embeddings = {}

    eff_rev = revision if revision is not None else (int(base_meta.get("revision", "0")) + 1)
    now_iso = dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    if schema_path:
        with open(schema_path, "r", encoding="utf-8") as sf:
            schema_def = json.load(sf)
    else:
        sample_keys = list(records[0].keys())
        schema_def = infer_schema_def(sample_keys, primary_key=name_col or "name")

    isf_ready = False
    session = None

    def ensure_session():
        nonlocal isf_ready, session
        if not isf_ready:
            if not isf.launch(model_name):
                raise RuntimeError(f"Failed to launch InspireFace model: {model_name}")
            opt = isf.HF_ENABLE_FACE_RECOGNITION | isf.HF_ENABLE_QUALITY
            session = isf.InspireFaceSession(opt, isf.HF_DETECT_MODE_ALWAYS_DETECT, max_detect_num=5)
            session.set_detection_confidence_threshold(min_det_conf)
            isf_ready = True

    tmp_out = output_path + ".tmp"
    conn = init_pack_db(tmp_out)

    extracted = 0
    reused = 0
    entities_without_photo = 0
    no_face: List[Dict[str, Any]] = []
    multi_face: List[Dict[str, Any]] = []
    low_quality: List[Dict[str, Any]] = []
    corrupt_img: List[Dict[str, Any]] = []

    for idx, rec in enumerate(records, 1):
        eid = _resolve_field(rec, id_col, ("entity_id", "student_id", "teacher_id", "employee_id", "user_id", "id")) or str(idx)
        display_name = _resolve_field(rec, name_col, ("display_name", "name", "teacher_name", "full_name", "passport_name")) or eid
        subtitle = _resolve_field(rec, subtitle_col, ("subtitle", "passport_name", "teacher_name", "title", "department", "nationality"))
        if subtitle and subtitle.lower() == display_name.lower():
            subtitle = None
        status_text = _resolve_field(rec, status_col, ("status_text", "st_status", "status"))
        updated_at = clean_str(rec.get("updated_at")) or now_iso
        entity_type = clean_str(rec.get("entity_type"))

        allowed_keys = _collect_allowed_keys_for_type(schema_def, entity_type) if schema_path else None
        fields: Dict[str, str] = {}
        for k, v in rec.items():
            if k in RESERVED_PHOTO_KEYS or k.lower() in SENSITIVE_DROP_KEYS:
                continue
            if allowed_keys is not None and k not in allowed_keys:
                continue
            cv = clean_str(v)
            if cv is not None:
                fields[k] = cv
        fields.setdefault("id", eid)
        if entity_type:
            fields["entity_type"] = entity_type
        if clean_str(rec.get("raw_id")):
            fields["raw_id"] = str(rec["raw_id"]).strip()
        if clean_str(rec.get("ref_code")):
            fields["ref_code"] = str(rec["ref_code"]).strip()
        tags_str = _build_tags_str(rec, schema_def, entity_type)
        if tags_str:
            fields["tags"] = tags_str
        fields_json = json.dumps(fields, ensure_ascii=False, separators=(",", ":"), sort_keys=True)

        photo_rels = _extract_photo_list(rec, photo_col)
        avatar_webp: Optional[bytes] = None
        entity_embs: List[Tuple[str, str, bytes, float, str, str]] = []

        if not photo_rels:
            entities_without_photo += 1
        else:
            for p_idx, rel in enumerate(photo_rels):
                photo_path = rel if os.path.isabs(rel) else os.path.join(photos_dir, rel)
                if not os.path.isfile(photo_path):
                    corrupt_img.append({"entity_id": eid, "file": rel, "error": "file not found"})
                    continue

                photo_hash = sha256_file(photo_path)
                emb_id = f"{eid}:primary" if p_idx == 0 else f"{eid}:p{p_idx}"
                cached_emb = base_embeddings.get(emb_id)
                cached_ent = base_entities.get(eid)

                if (
                    cached_emb
                    and cached_emb["source_hash"] == photo_hash
                    and (not include_avatars or avatar_webp is not None or (cached_ent and cached_ent.get("avatar_webp")))
                ):
                    reused += 1
                    if include_avatars and avatar_webp is None and cached_ent:
                        avatar_webp = cached_ent.get("avatar_webp")
                    entity_embs.append(
                        (
                            emb_id,
                            eid,
                            cached_emb["vector"],
                            float(cached_emb["quality"]),
                            photo_hash,
                            cached_emb["created_at"] or now_iso,
                        )
                    )
                    continue

                try:
                    pil_img = smart_resize(load_normalized_rgb(photo_path), min_side=320, max_side=1280)
                    bgr = pil_to_bgr(pil_img)
                    if normalize_lighting:
                        bgr = apply_gentle_clahe(bgr)
                        pil_img = bgr_to_pil(bgr)
                except Exception as exc:
                    corrupt_img.append({"entity_id": eid, "file": rel, "error": str(exc)})
                    continue

                ensure_session()
                faces = session.face_detection(bgr)
                if not faces:
                    no_face.append({"entity_id": eid, "name": display_name, "file": rel})
                    if include_avatars and avatar_webp is None:
                        avatar_webp = make_face_avatar_webp(pil_img, None, size=avatar_size)
                    continue

                if len(faces) > 1:
                    multi_face.append({"entity_id": eid, "name": display_name, "file": rel, "count": len(faces)})
                best = select_primary_face(faces)
                feat = np.asarray(session.face_feature_extract(bgr, best), dtype="<f4")
                norm = float(np.linalg.norm(feat))
                if norm > 0:
                    feat = feat / norm
                exts = session.face_pipeline(bgr, [best], isf.HF_ENABLE_QUALITY)
                quality = float(exts[0].quality_confidence) if exts else float(best.detection_confidence)
                if quality < 0.45:
                    low_quality.append({"entity_id": eid, "name": display_name, "file": rel, "quality": round(quality, 4)})
                if include_avatars and avatar_webp is None:
                    avatar_webp = make_face_avatar_webp(pil_img, best.location, size=avatar_size)

                entity_embs.append((emb_id, eid, feat.tobytes(), quality, photo_hash, now_iso))
                extracted += 1

        content_hash = compute_entity_hash(display_name, subtitle, status_text, fields_json, avatar_webp)
        conn.execute(
            """INSERT INTO entities
               (entity_id, display_name, subtitle, status_text, fields_json, avatar_webp, content_hash, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
            (eid, display_name, subtitle, status_text, fields_json, avatar_webp, content_hash, updated_at),
        )
        for erow in entity_embs:
            conn.execute(
                """INSERT INTO embeddings
                   (embedding_id, entity_id, vector, quality, source_hash, created_at)
                   VALUES (?, ?, ?, ?, ?, ?)""",
                erow,
            )

        if idx % 100 == 0 or idx == len(records):
            print(f"  processed {idx}/{len(records)} (extracted={extracted}, cached={reused}, no_face={len(no_face)})", flush=True)

    meta_items = {
        "format_version": FORMAT_VERSION,
        "pack_id": pack_id,
        "pack_name": pack_name,
        "description": description,
        "revision": str(eff_rev),
        "model_id": model_id,
        "model_name": model_name,
        "embedding_dim": str(DEFAULT_EMBEDDING_DIM),
        "recommended_threshold": str(threshold),
        "built_at": now_iso,
        "entity_count": str(len(records)),
        "embedding_count": str(extracted + reused),
        "schema_def": json.dumps(schema_def, ensure_ascii=False, separators=(",", ":")),
    }
    conn.executemany("INSERT INTO pack_meta (key, value) VALUES (?, ?)", list(meta_items.items()))
    conn.commit()
    conn.execute("VACUUM")
    conn.close()
    os.replace(tmp_out, output_path)

    elapsed = time.time() - t0
    size_bytes = os.path.getsize(output_path)
    pack_sha = sha256_file(output_path)

    report = {
        "built_at": now_iso,
        "output": output_path,
        "size_bytes": size_bytes,
        "sha256": pack_sha,
        "revision": eff_rev,
        "elapsed_seconds": round(elapsed, 2),
        "entities": len(records),
        "embeddings": extracted + reused,
        "extracted": extracted,
        "reused": reused,
        "without_photo": entities_without_photo,
        "no_face": no_face,
        "multi_face": multi_face,
        "low_quality": low_quality,
        "corrupt": corrupt_img,
    }
    if report_path:
        parent = os.path.dirname(os.path.abspath(report_path))
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(report_path, "w", encoding="utf-8") as rf:
            json.dump(report, rf, ensure_ascii=False, indent=2)

    return report
