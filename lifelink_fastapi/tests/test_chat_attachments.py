from __future__ import annotations

import hashlib
from io import BytesIO

import pytest
from PIL import Image

from app.chat_attachments import verify_chat_image_bytes


def image_bytes(format_name: str = "JPEG", *, exif: bytes | None = None) -> bytes:
    output = BytesIO()
    Image.new("RGB", (16, 12), (40, 80, 120)).save(output, format=format_name, exif=exif or b"")
    return output.getvalue()


@pytest.mark.parametrize(
    ("mime", "format_name"),
    [("image/jpeg", "JPEG"), ("image/png", "PNG"), ("image/webp", "WEBP")],
)
def test_valid_chat_images_match_content_type_size_and_sha256(mime, format_name):
    data = image_bytes(format_name)
    verify_chat_image_bytes(data, mime, len(data), hashlib.sha256(data).hexdigest())


def test_chat_image_rejects_a_mismatched_mime_type():
    data = image_bytes("PNG")
    with pytest.raises(ValueError, match="MIME type"):
        verify_chat_image_bytes(data, "image/jpeg", len(data), hashlib.sha256(data).hexdigest())


def test_chat_image_rejects_a_forged_size_or_digest():
    data = image_bytes()
    digest = hashlib.sha256(data).hexdigest()
    with pytest.raises(ValueError, match="size"):
        verify_chat_image_bytes(data, "image/jpeg", len(data) + 1, digest)
    with pytest.raises(ValueError, match="integrity"):
        verify_chat_image_bytes(data, "image/jpeg", len(data), "0" * 64)


def test_chat_image_rejects_embedded_metadata():
    exif = Image.Exif()
    exif[0x010E] = "Private camera metadata"
    data = image_bytes("JPEG", exif=exif.tobytes())
    with pytest.raises(ValueError, match="metadata"):
        verify_chat_image_bytes(data, "image/jpeg", len(data), hashlib.sha256(data).hexdigest())


def test_chat_image_rejects_non_image_payloads():
    payload = b"not an image"
    with pytest.raises(ValueError, match="valid decodable"):
        verify_chat_image_bytes(payload, "image/jpeg", len(payload), hashlib.sha256(payload).hexdigest())


def test_chat_image_rejects_unsupported_mime_types():
    payload = b"x"
    with pytest.raises(ValueError, match="Only JPEG"):
        verify_chat_image_bytes(payload, "application/pdf", len(payload), hashlib.sha256(payload).hexdigest())
