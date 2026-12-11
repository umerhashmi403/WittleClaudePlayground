#!/usr/bin/env bash
set -euo pipefail
# Verify both the release asset's SHA-256 and the upstream Android signing certificate.
url=https://github.com/ankidroid/Anki-Android/releases/download/v2.25.3/variant-abi-AnkiDroid-2.25.3-x86_64.apk
curl --retry 3 -fsSL "$url" -o /tmp/anki.apk
echo '154101f06f4ba286248fa4a26863f759d3a1631bd4b1d6790503ec35a85edac7  /tmp/anki.apk' | sha256sum -c -
sdk=$(find "$ANDROID_HOME/build-tools" -name apksigner | sort -V | tail -1)
"$sdk" verify --print-certs /tmp/anki.apk | tee /tmp/signature
grep -iF 'certificate SHA-256 digest: 2071534f0f4b5e54ae952dd275d70da6e3459ee69909d2ab1b4843c4c5b21a45' /tmp/signature
