Vendored from https://github.com/sevagh/demucs.onnx @ 81fa192e (MIT, see LICENSE).
Only change: ONNX Runtime header include path (prebuilt package layout).
Changes: ORT header include path; local headers included with quotes.
- get_fft_cfg() made static to avoid a duplicate symbol with demucs.cpp.
- demucs_model::env starts empty; OnnxBackend creates it with a custom logger.
- model_part / demucs_model::parts and chained execution in RunONNXInference (split model).
