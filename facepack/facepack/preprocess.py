"""Standard image preprocessing & quality auditing pipeline for any photo source.

Handles:
  - EXIF orientation transpose (fixes rotated phone portraits)
  - Color mode normalization (RGBA transparent -> clean neutral background, CMYK/L -> RGB)
  - Smart resolution scaling (upscale tiny thumbnails < min_side, downscale huge DSLR > max_side)
  - Optional gentle CLAHE illumination normalization for dark/backlit ID scans
  - InspireFace face detection + face quality + Laplacian sharpness + size audit
  - Clean face-centered square portrait WebP encoding
"""

import io
import json
import os
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np
from PIL import Image, ImageOps

Image.MAX_IMAGE_PIXELS = 25_000_000

IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".webp", ".bmp", ".tif", ".tiff"}


@dataclass
class PreprocessReportItem:
    relative_path: str
    status: str  # ok | no_face | multi_face | low_quality | too_blurry | too_small | corrupt
    orig_size: Optional[Tuple[int, int]] = None
    out_size: Optional[Tuple[int, int]] = None
    faces_found: int = 0
    face_px: int = 0
    quality: float = 0.0
    sharpness: float = 0.0
    note: str = ""


def load_normalized_rgb(path: str, bg_color: Tuple[int, int, int] = (240, 240, 240)) -> Image.Image:
    """Open any image safely, fix EXIF rotation, normalize 16-bit/transparency, return RGB PIL Image."""
    with Image.open(path) as raw:
        raw.load()
        img = ImageOps.exif_transpose(raw)
        if img.mode in ("I;16", "I;16L", "I;16B", "I", "F"):
            arr = np.asarray(img, dtype=np.float32)
            lo, hi = float(np.min(arr)), float(np.max(arr))
            if hi > lo:
                arr = np.clip((arr - lo) / (hi - lo) * 255.0, 0, 255).astype(np.uint8)
            else:
                arr = np.zeros_like(arr, dtype=np.uint8)
            return Image.fromarray(arr, mode="L").convert("RGB")
        if img.mode in ("RGBA", "LA") or (img.mode == "P" and "transparency" in img.info):
            rgba = img.convert("RGBA")
            canvas = Image.new("RGB", rgba.size, bg_color)
            canvas.paste(rgba, mask=rgba.split()[-1])
            return canvas
        if img.mode != "RGB":
            return img.convert("RGB")
        return img.copy()


def smart_resize(img: Image.Image, min_side: int = 320, max_side: int = 1280) -> Image.Image:
    """Ensure image short side >= min_side (if tiny) while NEVER exceeding max_side on long side."""
    w, h = img.size
    short_s = max(1, min(w, h))
    long_s = max(1, max(w, h))
    if long_s > max_side:
        scale = max_side / float(long_s)
        return img.resize((max(1, int(round(w * scale))), max(1, int(round(h * scale)))), Image.Resampling.LANCZOS)
    if short_s < min_side:
        scale = min(min_side / float(short_s), max_side / float(long_s))
        if scale > 1.0:
            return img.resize((max(1, int(round(w * scale))), max(1, int(round(h * scale)))), Image.Resampling.LANCZOS)
    return img


def apply_gentle_clahe(bgr: np.ndarray) -> np.ndarray:
    """Gentle LAB-space CLAHE luminance normalization for dark/backlit photos."""
    lab = cv2.cvtColor(bgr, cv2.COLOR_BGR2LAB)
    l_ch, a_ch, b_ch = cv2.split(lab)
    clahe = cv2.createCLAHE(clipLimit=1.8, tileGridSize=(8, 8))
    l_eq = clahe.apply(l_ch)
    merged = cv2.merge((l_eq, a_ch, b_ch))
    return cv2.cvtColor(merged, cv2.COLOR_LAB2BGR)


def laplacian_sharpness(bgr: np.ndarray, bbox: Tuple[int, int, int, int]) -> float:
    """Estimate focus sharpness inside the face bounding box via Laplacian variance."""
    h, w = bgr.shape[:2]
    x1 = max(0, int(bbox[0]))
    y1 = max(0, int(bbox[1]))
    x2 = min(w, int(bbox[2]))
    y2 = min(h, int(bbox[3]))
    if x2 - x1 < 8 or y2 - y1 < 8:
        return 0.0
    crop = cv2.cvtColor(bgr[y1:y2, x1:x2], cv2.COLOR_BGR2GRAY)
    crop = cv2.resize(crop, (112, 112), interpolation=cv2.INTER_AREA)
    return float(cv2.Laplacian(crop, cv2.CV_64F).var())


def pil_to_bgr(img: Image.Image) -> np.ndarray:
    return np.asarray(img)[:, :, ::-1].copy()


def bgr_to_pil(bgr: np.ndarray) -> Image.Image:
    return Image.fromarray(bgr[:, :, ::-1])


def crop_face_square(
    pil_img: Image.Image,
    bbox: Optional[Tuple[int, int, int, int]],
    size: int = 160,
    padding_ratio: float = 1.65,
) -> Image.Image:
    """Crop a portrait-friendly square centered slightly above the face center."""
    w, h = pil_img.size
    if bbox is not None:
        x1, y1, x2, y2 = bbox
        fw = max(1, x2 - x1)
        fh = max(1, y2 - y1)
        cx = (x1 + x2) / 2.0
        cy = (y1 + y2) / 2.0 - fh * 0.08
        side = max(fw, fh) * padding_ratio
        left = int(round(cx - side / 2.0))
        top = int(round(cy - side / 2.0))
        right = int(round(cx + side / 2.0))
        bottom = int(round(cy + side / 2.0))
        if left < 0:
            right = min(w, right - left)
            left = 0
        if top < 0:
            bottom = min(h, bottom - top)
            top = 0
        if right > w:
            left = max(0, left - (right - w))
            right = w
        if bottom > h:
            top = max(0, top - (bottom - h))
            bottom = h
        crop = pil_img.crop((left, top, right, bottom))
    else:
        side = min(w, h)
        left = (w - side) // 2
        top = (h - side) // 2
        crop = pil_img.crop((left, top, left + side, top + side))
    return ImageOps.fit(crop, (size, size), method=Image.Resampling.LANCZOS)


def make_face_avatar_webp(
    pil_img: Image.Image,
    bbox: Optional[Tuple[int, int, int, int]],
    size: int = 160,
    quality: int = 78,
) -> bytes:
    sq = crop_face_square(pil_img, bbox, size=size)
    buf = io.BytesIO()
    sq.save(buf, format="WEBP", quality=quality, method=4)
    return buf.getvalue()


def select_primary_face(faces: List[Any]) -> Any:
    """Pick the most prominent face (area * detection confidence)."""
    def score(fc: Any) -> float:
        x1, y1, x2, y2 = fc.location
        return max(1, (x2 - x1) * (y2 - y1)) * float(fc.detection_confidence)
    return max(faces, key=score)


def preprocess_directory(
    input_dir: str,
    output_dir: str,
    *,
    model_name: str = "Pikachu",
    min_side: int = 320,
    max_side: int = 1024,
    min_face_px: int = 64,
    min_quality: float = 0.45,
    min_sharpness: float = 25.0,
    normalize_lighting: bool = False,
    crop_portrait_size: Optional[int] = None,
    jpeg_quality: int = 92,
    report_path: Optional[str] = None,
) -> Dict[str, Any]:
    """Batch-preprocess & audit a photo directory (preserving subfolder structure)."""
    import inspireface as isf

    ok = isf.launch(model_name)
    if not ok:
        raise RuntimeError(f"Failed to launch InspireFace model: {model_name}")
    opt = isf.HF_ENABLE_FACE_RECOGNITION | isf.HF_ENABLE_QUALITY
    session = isf.InspireFaceSession(opt, isf.HF_DETECT_MODE_ALWAYS_DETECT, max_detect_num=5)
    session.set_detection_confidence_threshold(0.4)

    os.makedirs(output_dir, exist_ok=True)
    items: List[PreprocessReportItem] = []

    files: List[str] = []
    for root, _, fnames in os.walk(input_dir):
        for fn in sorted(fnames):
            if os.path.splitext(fn)[1].lower() in IMAGE_EXTENSIONS:
                files.append(os.path.join(root, fn))

    seen_out_rels = set()
    for idx, src in enumerate(files, 1):
        rel = os.path.relpath(src, input_dir)
        stem, ext = os.path.splitext(rel)
        out_rel = stem + ".jpg"
        if out_rel in seen_out_rels:
            out_rel = f"{stem}_{ext.lstrip('.').lower()}.jpg"
        seen_out_rels.add(out_rel)
        dst = os.path.join(output_dir, out_rel)
        os.makedirs(os.path.dirname(dst), exist_ok=True)

        try:
            pil_orig = load_normalized_rgb(src)
            orig_size = pil_orig.size
            pil_img = smart_resize(pil_orig, min_side=min_side, max_side=max_side)
            bgr = pil_to_bgr(pil_img)
            if normalize_lighting:
                bgr = apply_gentle_clahe(bgr)
                pil_img = bgr_to_pil(bgr)
        except Exception as exc:
            items.append(PreprocessReportItem(relative_path=rel, status="corrupt", note=str(exc)))
            continue

        faces = session.face_detection(bgr)
        if not faces:
            items.append(
                PreprocessReportItem(
                    relative_path=rel,
                    status="no_face",
                    orig_size=orig_size,
                    out_size=pil_img.size,
                    note="No face detected after EXIF fix and resize",
                )
            )
            continue

        best = select_primary_face(faces)
        x1, y1, x2, y2 = best.location
        face_px = min(max(0, x2 - x1), max(0, y2 - y1))
        exts = session.face_pipeline(bgr, [best], isf.HF_ENABLE_QUALITY)
        quality = float(exts[0].quality_confidence) if exts else float(best.detection_confidence)
        sharp = laplacian_sharpness(bgr, best.location)

        status = "ok"
        notes: List[str] = []
        if len(faces) > 1:
            status = "multi_face"
            notes.append(f"{len(faces)} faces detected; largest selected")
        if face_px < min_face_px:
            status = "too_small"
            notes.append(f"face {face_px}px < {min_face_px}px")
        if quality < min_quality:
            status = "low_quality"
            notes.append(f"quality {quality:.3f} < {min_quality}")
        if sharp < min_sharpness:
            if status == "ok":
                status = "too_blurry"
            notes.append(f"sharpness {sharp:.1f} < {min_sharpness}")

        out_pil = crop_face_square(pil_img, best.location, size=crop_portrait_size, padding_ratio=2.0) if crop_portrait_size else pil_img
        out_pil.save(dst, format="JPEG", quality=jpeg_quality, subsampling=0)
        items.append(
            PreprocessReportItem(
                relative_path=rel,
                status=status,
                orig_size=orig_size,
                out_size=out_pil.size,
                faces_found=len(faces),
                face_px=face_px,
                quality=round(quality, 4),
                sharpness=round(sharp, 1),
                note="; ".join(notes),
            )
        )
        if idx % 50 == 0 or idx == len(files):
            print(f"  preprocessed {idx}/{len(files)}", flush=True)

    counts: Dict[str, int] = {}
    for it in items:
        counts[it.status] = counts.get(it.status, 0) + 1

    summary = {
        "total": len(items),
        "counts": counts,
        "issues": [
            {
                "file": it.relative_path,
                "status": it.status,
                "faces_found": it.faces_found,
                "face_px": it.face_px,
                "quality": it.quality,
                "sharpness": it.sharpness,
                "note": it.note,
            }
            for it in items
            if it.status != "ok"
        ],
    }

    if report_path:
        parent = os.path.dirname(os.path.abspath(report_path))
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(report_path, "w", encoding="utf-8") as rf:
            json.dump(summary, rf, ensure_ascii=False, indent=2)

    return summary
