"""Unified CLI for AuraID FacePack toolchain (`facepack`)."""

import argparse
import functools
import http.server
import json
import os
import socket
import sys
import urllib.request

from . import DEFAULT_MODEL_ID, DEFAULT_MODEL_NAME, DEFAULT_THRESHOLD
from .builder import build_facepack
from .diagnostics import inspect_pack, test_match_image, verify_imposter_separation
from .patcher import apply_patch, generate_diff_patch, update_ota_manifest
from .preprocess import preprocess_directory


def _cmd_preprocess(args: argparse.Namespace) -> int:
    summary = preprocess_directory(
        args.input_dir,
        args.output_dir,
        model_name=args.model_name,
        min_side=args.min_side,
        max_side=args.max_side,
        min_face_px=args.min_face_px,
        min_quality=args.min_quality,
        min_sharpness=args.min_sharpness,
        normalize_lighting=args.normalize_lighting,
        crop_portrait_size=args.crop_portrait,
        report_path=args.report,
    )
    print(json.dumps(summary["counts"], ensure_ascii=False, indent=2))
    print(f"Total: {summary['total']}, issues: {len(summary['issues'])}")
    return 0


def _cmd_build(args: argparse.Namespace) -> int:
    report = build_facepack(
        manifest_path=args.manifest,
        photos_dir=args.photos_dir,
        output_path=args.output,
        pack_id=args.pack_id,
        pack_name=args.pack_name,
        description=args.description,
        schema_path=args.schema,
        id_col=args.id_col,
        name_col=args.name_col,
        subtitle_col=args.subtitle_col,
        status_col=args.status_col,
        photo_col=args.photo_col,
        base_pack=args.base,
        revision=args.revision,
        model_name=args.model_name,
        model_id=args.model_id,
        threshold=args.threshold,
        avatar_size=args.avatar_size,
        include_avatars=not args.no_avatars,
        normalize_lighting=args.normalize_lighting,
        report_path=args.report,
    )
    print(
        f"Built {report['output']} ({report['size_bytes']/1024/1024:.2f} MB, rev={report['revision']}) "
        f"in {report['elapsed_seconds']}s — entities={report['entities']}, embeddings={report['embeddings']} "
        f"(extracted={report['extracted']}, cached={report['reused']}, no_face={len(report['no_face'])})"
    )

    if args.patch_out and args.base and os.path.isfile(args.base):
        patch = generate_diff_patch(args.base, args.output, args.patch_out, compress=not args.no_gzip_patch)
        print(
            f"Patch -> {args.patch_out} ({os.path.getsize(args.patch_out)/1024:.1f} KB): "
            f"rev {patch['from_revision']}->{patch['to_revision']}"
        )

    if args.ota_manifest:
        patch_arg = args.patch_out if (args.patch_out and args.base and os.path.isfile(args.base)) else None
        update_ota_manifest(args.ota_manifest, args.output, patch_arg)
        print(f"OTA manifest -> {args.ota_manifest}")
    return 0


def _cmd_diff(args: argparse.Namespace) -> int:
    patch = generate_diff_patch(args.old_pack, args.new_pack, args.output, compress=not args.no_gzip)
    print(
        f"Generated {args.output} ({os.path.getsize(args.output)/1024:.1f} KB): "
        f"rev {patch['from_revision']}->{patch['to_revision']}, "
        f"+~{len(patch['upsert_entities'])} entities, -{len(patch['delete_entity_ids'])} entities"
    )
    return 0


def _cmd_apply(args: argparse.Namespace) -> int:
    patch = apply_patch(args.pack, args.patch)
    print(f"Applied {args.patch} -> {args.pack} is now rev {patch['to_revision']}")
    return 0


def _cmd_inspect(args: argparse.Namespace) -> int:
    print(json.dumps(inspect_pack(args.pack), ensure_ascii=False, indent=2))
    return 0


def _cmd_verify(args: argparse.Namespace) -> int:
    print(json.dumps(verify_imposter_separation(args.pack, top_k=args.top_k), ensure_ascii=False, indent=2))
    return 0


def _cmd_test_match(args: argparse.Namespace) -> int:
    matches = test_match_image(args.pack, args.image, top_k=args.top_k)
    if not matches:
        print("No face detected in query image.")
        return 1
    for rank, (eid, name, score) in enumerate(matches, 1):
        print(f"  #{rank}  {name} (id={eid})  cosine={score:.4f}")
    return 0


def _cmd_publish(args: argparse.Namespace) -> int:
    """Publish .facepack, .facepatch, and manifest.json atomically to any AuraID Gateway (artifacts first, manifest last)."""
    base = (args.gateway_url or args.worker_url or "").rstrip("/")
    if not base:
        raise SystemExit("Please provide --gateway-url")
    directory = os.path.abspath(args.directory)
    manifest_file = os.path.join(directory, "manifest.json")
    if not os.path.isfile(manifest_file):
        raise SystemExit(f"manifest.json not found in {directory}")
    with open(manifest_file, "r", encoding="utf-8") as f:
        manifest = json.load(f)

    files_to_upload = []
    full_f = manifest.get("full_pack", {}).get("file")
    if full_f:
        files_to_upload.append(os.path.basename(full_f))
    for p in manifest.get("patches", []):
        if p.get("file"):
            files_to_upload.append(os.path.basename(p["file"]))
    # Always publish manifest.json LAST so phones see atomic revisions
    files_to_upload.append("manifest.json")

    for fname in files_to_upload:
        fpath = os.path.join(directory, fname)
        if not os.path.isfile(fpath):
            print(f"  skip missing {fname}")
            continue
        with open(fpath, "rb") as fh:
            data = fh.read()
        req = urllib.request.Request(
            f"{base}/v1/admin/publish/{fname}",
            data=data,
            method="PUT",
            headers={
                "Authorization": f"Bearer {args.admin_key}",
                "User-Agent": "AuraID-FacePack-CLI/1.3",
                "Content-Type": "application/json" if fname.endswith(".json") else "application/octet-stream",
            },
        )
        with urllib.request.urlopen(req, timeout=60) as resp:
            body = resp.read().decode("utf-8", "replace")
            print(f"  uploaded {fname} ({len(data)/1024:.1f} KB) -> {resp.status} {body}")
    return 0


def _cmd_serve(args: argparse.Namespace) -> int:
    directory = os.path.abspath(args.directory)
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=directory)
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        lan_ip = s.getsockname()[0]
        s.close()
    except Exception:
        lan_ip = "127.0.0.1"
    print(f"Serving {directory}")
    print(f"  AuraID OTA URL: http://{lan_ip}:{args.port}/manifest.json")
    print("Press Ctrl+C to stop.")
    server = http.server.ThreadingHTTPServer(("0.0.0.0", args.port), handler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopped.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(prog="facepack", description="AuraID Universal FacePack CLI")
    sub = parser.add_subparsers(dest="cmd", required=True)

    pp = sub.add_parser("preprocess", help="Normalize, audit, and clean source photos before building")
    pp.add_argument("--input-dir", required=True)
    pp.add_argument("--output-dir", required=True)
    pp.add_argument("--model-name", default=DEFAULT_MODEL_NAME)
    pp.add_argument("--min-side", type=int, default=320)
    pp.add_argument("--max-side", type=int, default=1024)
    pp.add_argument("--min-face-px", type=int, default=64)
    pp.add_argument("--min-quality", type=float, default=0.45)
    pp.add_argument("--min-sharpness", type=float, default=25.0)
    pp.add_argument("--normalize-lighting", action="store_true")
    pp.add_argument("--crop-portrait", type=int, default=None, help="Optional square portrait crop size (e.g. 512)")
    pp.add_argument("--report", help="Write audit JSON report")
    pp.set_defaults(func=_cmd_preprocess)

    pb = sub.add_parser("build", help="Build a universal .facepack from JSON, CSV, or folder-per-person")
    pb.add_argument("--manifest", help="Optional JSON or CSV metadata file (omit for folder-per-person mode)")
    pb.add_argument("--photos-dir", required=True, help="Directory of source photos")
    pb.add_argument("--output", required=True, help="Output .facepack path")
    pb.add_argument("--schema", help="Optional UI schema_def JSON file")
    pb.add_argument("--pack-id", default="custom_roster")
    pb.add_argument("--pack-name", default="Custom Roster")
    pb.add_argument("--description", default="")
    pb.add_argument("--id-col", help="Column/key for entity_id")
    pb.add_argument("--name-col", help="Column/key for display_name")
    pb.add_argument("--subtitle-col", help="Column/key for subtitle")
    pb.add_argument("--status-col", help="Column/key for status_text")
    pb.add_argument("--photo-col", help="Column/key for photo filename(s)")
    pb.add_argument("--base", help="Previous .facepack for incremental caching & patch generation")
    pb.add_argument("--patch-out", help="Output .facepatch path (when --base is set)")
    pb.add_argument("--no-gzip-patch", action="store_true")
    pb.add_argument("--ota-manifest", help="Create/update static manifest.json for OTA sync")
    pb.add_argument("--revision", type=int, default=None)
    pb.add_argument("--model-name", default=DEFAULT_MODEL_NAME)
    pb.add_argument("--model-id", default=DEFAULT_MODEL_ID)
    pb.add_argument("--threshold", type=float, default=DEFAULT_THRESHOLD)
    pb.add_argument("--avatar-size", type=int, default=160)
    pb.add_argument("--no-avatars", action="store_true")
    pb.add_argument("--normalize-lighting", action="store_true")
    pb.add_argument("--report", help="Write JSON extraction report")
    pb.set_defaults(func=_cmd_build)

    pd = sub.add_parser("diff", help="Generate differential .facepatch between two .facepack files")
    pd.add_argument("old_pack")
    pd.add_argument("new_pack")
    pd.add_argument("-o", "--output", required=True)
    pd.add_argument("--no-gzip", action="store_true")
    pd.set_defaults(func=_cmd_diff)

    pa = sub.add_parser("apply", help="Apply a .facepatch onto a .facepack transactionally")
    pa.add_argument("pack")
    pa.add_argument("patch")
    pa.set_defaults(func=_cmd_apply)

    pi = sub.add_parser("inspect", help="Inspect .facepack metadata & quality stats")
    pi.add_argument("pack")
    pi.set_defaults(func=_cmd_inspect)

    pv = sub.add_parser("verify", help="Check pairwise imposter similarities & collision risks")
    pv.add_argument("pack")
    pv.add_argument("--top-k", type=int, default=10)
    pv.set_defaults(func=_cmd_verify)

    pt = sub.add_parser("test-match", help="Test matching a single query photo against a .facepack")
    pt.add_argument("pack")
    pt.add_argument("image")
    pt.add_argument("--top-k", type=int, default=5)
    pt.set_defaults(func=_cmd_test_match)

    ps = sub.add_parser("serve", help="Serve dist/ over local HTTP for instant phone OTA sync testing")
    ps.add_argument("directory", nargs="?", default="dist")
    ps.add_argument("--port", type=int, default=8080)
    ps.set_defaults(func=_cmd_serve)

    ppub = sub.add_parser("publish", help="Upload dist/ (.facepack, .facepatch, manifest.json) to any AuraID Gateway")
    ppub.add_argument("directory", nargs="?", default="dist")
    ppub.add_argument("--gateway-url", help="Remote gateway base URL, e.g. https://api.example.com")
    ppub.add_argument("--worker-url", help="Alias for --gateway-url")
    ppub.add_argument("--admin-key", required=True, help="ADMIN_PUBLISH_KEY configured on the gateway")
    ppub.set_defaults(func=_cmd_publish)

    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
