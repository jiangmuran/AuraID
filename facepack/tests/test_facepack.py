"""Unit tests for AuraID FacePack toolchain (schema, patcher, OTA manifest, preprocessing)."""

import json
import os
import tempfile
import unittest

import numpy as np
from PIL import Image

from facepack.patcher import apply_patch, generate_diff_patch, update_ota_manifest
from facepack.preprocess import load_normalized_rgb, smart_resize
from facepack.schema import compute_entity_hash, infer_schema_def, init_pack_db, load_pack


def _create_dummy_pack(path: str, revision: int, entities: list) -> None:
    conn = init_pack_db(path)
    for eid, name, role, seed in entities:
        fields = {"id": eid, "name": name, "role": role}
        fjson = json.dumps(fields, sort_keys=True)
        chash = compute_entity_hash(name, role, "Active", fjson, None)
        conn.execute(
            """INSERT INTO entities
               (entity_id, display_name, subtitle, status_text, fields_json, avatar_webp, content_hash, updated_at)
               VALUES (?, ?, ?, ?, ?, NULL, ?, '2026-01-01T00:00:00Z')""",
            (eid, name, role, "Active", fjson, chash),
        )
        rng = np.random.default_rng(seed)
        vec = rng.standard_normal(512).astype("<f4")
        vec = vec / np.linalg.norm(vec)
        conn.execute(
            """INSERT INTO embeddings
               (embedding_id, entity_id, vector, quality, source_hash, created_at)
               VALUES (?, ?, ?, 0.9, ?, '2026-01-01T00:00:00Z')""",
            (f"{eid}:primary", eid, vec.tobytes(), f"hash-{seed}"),
        )

    meta = {
        "format_version": "1",
        "pack_id": "test_pack",
        "pack_name": "Test Pack",
        "description": "Unit Test",
        "revision": str(revision),
        "model_id": "inspireface:Pikachu:4.0",
        "model_name": "Pikachu",
        "embedding_dim": "512",
        "recommended_threshold": "0.48",
        "built_at": "2026-01-01T00:00:00Z",
        "schema_def": json.dumps(infer_schema_def(["id", "name", "role"])),
    }
    conn.executemany("INSERT INTO pack_meta (key, value) VALUES (?, ?)", list(meta.items()))
    conn.commit()
    conn.close()


class TestFacePack(unittest.TestCase):
    def test_diff_apply_and_ota_manifest(self):
        with tempfile.TemporaryDirectory() as d:
            p1 = os.path.join(d, "v1.facepack")
            p2 = os.path.join(d, "v2.facepack")
            patch = os.path.join(d, "patch_1_to_2.facepatch")
            manifest = os.path.join(d, "manifest.json")

            _create_dummy_pack(p1, 1, [("1", "Alice", "Engineer", 10), ("2", "Bob", "Designer", 20)])
            _create_dummy_pack(p2, 2, [("1", "Alice Lin", "Staff Engineer", 10), ("3", "Cara", "PM", 30)])

            diff_obj = generate_diff_patch(p1, p2, patch, compress=True)
            self.assertEqual(diff_obj["from_revision"], 1)
            self.assertEqual(diff_obj["to_revision"], 2)
            self.assertEqual(diff_obj["delete_entity_ids"], ["2"])
            self.assertEqual(len(diff_obj["upsert_entities"]), 2)
            self.assertEqual(len(diff_obj["upsert_embeddings"]), 1)  # Alice's photo hash unchanged!

            apply_patch(p1, patch)
            m1, e1, b1 = load_pack(p1)
            m2, e2, b2 = load_pack(p2)
            self.assertEqual(m1["revision"], "2")
            self.assertEqual(set(e1.keys()), set(e2.keys()))
            self.assertEqual(e1["1"]["display_name"], "Alice Lin")
            self.assertNotIn("2", e1)
            self.assertEqual(set(b1.keys()), set(b2.keys()))

            ota = update_ota_manifest(manifest, p2, patch)
            self.assertEqual(ota["latest_revision"], 2)
            self.assertEqual(len(ota["patches"]), 1)

    def test_preprocess_rgba_and_resize(self):
        with tempfile.TemporaryDirectory() as d:
            src = os.path.join(d, "tiny_rgba.png")
            Image.new("RGBA", (100, 120), (10, 20, 30, 128)).save(src)
            rgb = load_normalized_rgb(src)
            self.assertEqual(rgb.mode, "RGB")
            resized = smart_resize(rgb, min_side=320, max_side=1024)
            self.assertGreaterEqual(min(resized.size), 320)


if __name__ == "__main__":
    unittest.main()
