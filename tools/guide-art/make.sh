#!/bin/sh
# Pictures for the tour and the guide, from the app's own pages. Needs Python with Pillow.
set -e
cd "$(dirname "$0")/../.."
VLINK_GUIDE_ART=1 ./gradlew :app:testSideloadDebugUnitTest --tests '*GuideArtTest' --rerun -q
python3 tools/guide-art/crop.py
