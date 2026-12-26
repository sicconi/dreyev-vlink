"""Builds third_party_notices.txt for one flavor from its lic.tsv (see README.md).
Pass "aa" as the 4th argument for the AA app: it adds the car library and the lane and voice models."""
import sys, collections
tsv, apache_txt, out = sys.argv[1], sys.argv[2], sys.argv[3]
aa = sys.argv[4:] == ['aa']
rows = [l.rstrip('\n').split('\t') for l in open(tsv, encoding='utf-8') if l.strip()]

def bucket(r):
    g, a, lic = r[0], r[1], r[4]
    if g in ('com.google.android.gms', 'com.google.android.play'): return 'GOOGLE'
    if a == 'camera-core': return 'APACHE'          # also bundles libyuv (BSD-3), listed below
    if 'Apache' in lic: return 'APACHE'
    if 'MIT' in lic: return 'MIT'                    # checker-compat-qual: GPL2+CPE or MIT, MIT chosen
    if 'BSD' in lic: return 'BSD'
    return 'OTHER:' + lic

groups = collections.defaultdict(list)
for r in rows: groups[bucket(r)].append(r)
other = [k for k in groups if k.startswith('OTHER')]
if other: sys.exit('Unclassified licenses: %s' % other)

def lst(rs): return '\n'.join('  - %s:%s %s' % (r[0], r[1], r[2]) for r in rs)

BSD3 = """Redistribution and use in source and binary forms, with or without modification, are
permitted provided that the following conditions are met:
1. Redistributions of source code must retain the above copyright notice, this list of
   conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright notice, this list of
   conditions and the following disclaimer in the documentation and/or other materials
   provided with the distribution.
3. Neither the name of the copyright holder nor the names of its contributors may be used to
   endorse or promote products derived from this software without specific prior written
   permission.
THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER
IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT
OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE."""

MIT = """Permission is hereby granted, free of charge, to any person obtaining a copy of this software
and associated documentation files (the "Software"), to deal in the Software without
restriction, including without limitation the rights to use, copy, modify, merge, publish,
distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the
Software is furnished to do so, subject to the following conditions:
The above copyright notice and this permission notice shall be included in all copies or
substantial portions of the Software.
THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT
OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE."""

WAKE = """
  - openWakeWord melspectrogram and speech embedding feature models (github.com/dscripka/openWakeWord;
    the embedding model is derived from Google's speech_embedding model, Apache License 2.0).
    The "Hey Drive" classifier on top of them was trained for this app.""" if aa else ""

LANES = """

  - TwinLiteNet lane detection model code (github.com/chequanghuy/TwinLiteNet)
  Copyright (c) 2023 Chế Quang Huy
  Note: the TwinLiteNet weights in this build were trained on the BDD100K dataset, which is
  licensed for non-commercial use only. This build is for testing.""" if aa else ""

text = f"""dreyev VLink: open-source and third-party notices

This app is built with the open-source software below. Each is used under its license; the
full license texts follow the lists.

== Apache License 2.0 ({len(groups['APACHE'])} libraries) ==
AndroidX (Jetpack Compose, CameraX, {"Android for Cars App Library, " if aa else ""}DataStore, Lifecycle, ...),
Kotlin, MediaPipe Tasks, LiteRT (TensorFlow Lite), Guava, Maps Compose and their dependencies:
{lst(groups['APACHE'])}

== Models ==
Models (Apache License 2.0):
  - EfficientDet-Lite0 / EfficientDet-Lite2 object detection models (MediaPipe / TensorFlow)
  - MediaPipe Face Landmarker (face detector, Face Mesh V2 and blendshapes models; Google){WAKE}

== MIT License ==
{lst(groups['MIT'])}
  Copyright (c) 2004-present by the Checker Framework developers
  (checker-compat-qual is offered under GPL 2 with Classpath exception or MIT; used under MIT.){LANES}

== BSD 3-Clause License ==
{lst(groups['BSD'])}
  Copyright 2008 Google Inc.
  - libyuv (inside androidx.camera:camera-core)
  Copyright 2011 The LibYuv Project Authors.

== Google Play services, Play Core and Google Maps SDK (not open source) ==
{lst(groups['GOOGLE'])}
  Used under the Android Software Development Kit License
  (https://developer.android.com/studio/terms), the Play Core Software Development Kit Terms of
  Service (https://developer.android.com/guide/playcore/license) and the Google Maps Platform Terms of Service
  (https://cloud.google.com/maps-platform/terms). Map data (c) Google and its data providers.

== Map data ==
Posted speed limits: (c) OpenStreetMap contributors, available under the Open Database License
(https://www.openstreetmap.org/copyright).

== Vehicle data ==
Hyundai IONIQ 5 PID definitions are partly based on OBDb/Hyundai-IONIQ-5
(https://github.com/OBDb/Hyundai-IONIQ-5), licensed CC BY-SA 4.0
(https://creativecommons.org/licenses/by-sa/4.0/). Changes to that data are shared under the
same license. Also consulted: Esprit1st/Hyundai-Ioniq-5-Torque-Pro-PIDs, meatpiHQ/wican-fw.


== MIT License (full text) ==
{MIT}

== BSD 3-Clause License (full text) ==
{BSD3}

== Apache License 2.0 (full text) ==
{open(apache_txt, encoding='utf-8').read().strip()}
"""
open(out, 'w', encoding='utf-8').write(text)
print('apache', len(groups['APACHE']), 'mit', len(groups['MIT']), 'bsd', len(groups['BSD']), 'google', len(groups['GOOGLE']))
