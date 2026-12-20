#!/usr/bin/env bash
# Downloads the launcher's on-device speech recognition model (GigaAM v4, Russian and
# English, MIT) and Silero VAD into this folder, checking each file's SHA-256. The build
# copies them to /product/etc/isoline/speech, where the launcher finds them without a
# download of its own.
set -euo pipefail
cd "$(dirname "$0")"
HF=https://huggingface.co/csukuangfj/sherpa-onnx-nemo-transducer-punct-giga-am-v4-ru-en-2026-11-28/resolve/main
MODEL=giga-am-v4-ru-en-punct
mkdir -p "$MODEL"
fetch() {
    local url=$1 out=$2 sha=$3
    if [ -f "$out" ] && echo "$sha  $out" | sha256sum -c --status; then return; fi
    curl -fSL -o "$out.part" "$url"
    echo "$sha  $out.part" | sha256sum -c --status || { echo "bad checksum: $out" >&2; rm -f "$out.part"; exit 1; }
    mv "$out.part" "$out"
}
fetch "$HF/encoder.int8.onnx" "$MODEL/encoder.int8.onnx" fb46dc31e87e4984dae9a2505dceb2cb9bf7b45dc12992dd09425dc0a773ce9d
fetch "$HF/decoder.onnx" "$MODEL/decoder.onnx" af4b2b18119edd8886f7f1707e425fdf6d33b04fecee10694946c097b75073d2
fetch "$HF/joiner.onnx" "$MODEL/joiner.onnx" 5dd00da87105cefba92ee239a04d6e1fdb8b22c3e8240223aa435da732828aee
fetch "$HF/tokens.txt" "$MODEL/tokens.txt" 4af4f59269ff664ea6a55838b12fa0cb5e07bd5e019202b4d38b3fbc9275e923
fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx silero_vad.onnx 9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6
echo "speech model ready in $(pwd)"
