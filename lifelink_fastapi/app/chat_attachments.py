"""Server-side verification for private LifeLink chat image uploads."""
from __future__ import annotations

import hashlib
from io import BytesIO

from PIL import Image, UnidentifiedImageError

MAX_CHAT_IMAGE_BYTES = 10 * 1024 * 1024
MAX_CHAT_IMAGE_PIXELS = 20_000_000
MIME_FORMATS = {
    "image/jpeg": "JPEG",
    "image/png": "PNG",
    "image/webp": "WEBP",
}


def verify_chat_image_bytes(data: bytes, mime_type: str, size_bytes: int, sha256: str) -> None:
    """Reject spoofed, oversized, corrupt, or metadata-bearing chat images."""
    if mime_type not in MIME_FORMATS:
        raise ValueError("Only JPEG, PNG, and WebP images are supported")
    if not data or len(data) > MAX_CHAT_IMAGE_BYTES or len(data) != size_bytes:
        raise ValueError("The uploaded image size does not match its metadata")
    if hashlib.sha256(data).hexdigest() != sha256:
        raise ValueError("The uploaded image failed its integrity check")
    try:
        with Image.open(BytesIO(data)) as image:
            if image.format != MIME_FORMATS[mime_type]:
                raise ValueError("The uploaded image content does not match its MIME type")
            width, height = image.size
            if width <= 0 or height <= 0 or width * height > MAX_CHAT_IMAGE_PIXELS:
                raise ValueError("The uploaded image dimensions are not supported")
            if image.getexif():
                raise ValueError("The uploaded image contains metadata; reselect it from the app")
        # Metadata inspection may consume the decoder stream. Pillow requires
        # verify() to run on a freshly opened image before any other operation.
        with Image.open(BytesIO(data)) as verification_image:
            verification_image.verify()
    except (UnidentifiedImageError, OSError, Image.DecompressionBombError) as exc:
        raise ValueError("The uploaded image is not a valid decodable image") from exc
