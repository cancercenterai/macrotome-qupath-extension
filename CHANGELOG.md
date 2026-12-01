# Changelog

## 0.2.0 (2026-12-01)

First release of the extension, for QuPath 0.7.

- Extensions › macrotome › Segment tissue, pen and quality: adds `tissue`, `pen` and `quality` annotations to the
  open image, with a dialog for the model, device, tile size and threshold. Each run is recorded in the Workflow tab.
- Scripting API: `qupath.ext.macrotome.Macrotome.builder()…build().segment(imageData)`.
- Models SegFormer (`macrotome-segformer-0.2`) and SegFormer fast (`macrotome-segformer-fast-0.1`), downloaded from
  Hugging Face on first use at pinned revisions and checked against their SHA-256; bfloat16 on NVIDIA GPUs, float32
  elsewhere.
- `scripts/macrotome.groovy` does the same in QuPath without the extension.
