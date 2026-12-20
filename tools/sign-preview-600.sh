#!/usr/bin/env bash
# The preview has its own app ID. No stable credential is loaded, copied or replaced.
set -euo pipefail
umask 077
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export PREVIEW_PASS
PREVIEW_PASS=$(openssl rand -hex 32)
keytool -genkeypair -keystore "$tmp/preview.p12" -alias preview600 -storepass:env PREVIEW_PASS \
  -keypass:env PREVIEW_PASS -keyalg RSA -keysize 3072 -validity 3650 -dname "CN=VLESS Card standalone preview 600"
bt="${ANDROID_HOME:?}/build-tools/34.0.0"
mkdir -p preview-out
for abi in arm64-v8a armeabi-v7a universal; do
  apk="preview-out/vless-card-3.0.0-preview-$abi.apk"
  input="lite/build/outputs/apk/release/lite-$abi-release-unsigned.apk"
  "$bt/aapt" dump badging "$input" > "$tmp/meta"
  grep -F "package: name='com.vlesscardvpn.preview600' versionCode='600' versionName='3.0.0-preview'" "$tmp/meta"
  "$bt/zipalign" -f -p 4 "$input" "$tmp/aligned.apk"
  "$bt/apksigner" sign --ks "$tmp/preview.p12" --ks-key-alias preview600 --ks-pass env:PREVIEW_PASS \
    --key-pass env:PREVIEW_PASS --v4-signing-enabled false --out "$apk" "$tmp/aligned.apk"
  "$bt/apksigner" verify --print-certs "$apk"
  "$bt/zipalign" -c -p 4 "$apk"
  unzip -tq "$apk"
  arch=$abi
  if [[ $abi == universal ]]; then arch=x86_64; fi
  unzip -Z1 "$apk" > "$tmp/files"
  if grep -Eq "lib(Tor|Lyrebird|byedpi|tpws|Conjure)\.so|assets/.*\.dat$" "$tmp/files"; then exit 1; fi
  grep -Fxq "assets/ranges.bin" "$tmp/files"
  for lib in libgojni.so libhev-socks5-tunnel.so; do
    grep -Fxq "lib/$arch/$lib" "$tmp/files"
  done
done
(cd preview-out && sha256sum vless-card-3.0.0-preview-*.apk > SHA256SUMS.txt)
