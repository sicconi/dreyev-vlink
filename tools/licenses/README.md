# Third-party notices

`app/src/main/assets/third_party_notices.txt` lists every library the app ships (both flavors,
release runtime classpath, direct and indirect) with its license, plus the models and vehicle
data. The app shows it in Settings > Open-source licenses.

Refresh it after changing dependencies (from the repo root):

```sh
for c in sideloadReleaseRuntimeClasspath playReleaseRuntimeClasspath; do
  ./gradlew -q :app:dependencies --configuration $c | grep -o '[a-zA-Z0-9_.-]*:[a-zA-Z0-9_.-]*:[0-9][^ ()]*\( -> [^ ()]*\)\?'
done | sed 's/:\([^:]*\) -> \(.*\)$/:\2/' | sort -u > /tmp/deps.txt
(cd /tmp && python3 -I "$OLDPWD/tools/licenses/pom_licenses.py") > /tmp/lic.tsv   # reads /tmp/deps.txt and the Gradle cache POMs
python3 -I tools/licenses/notices.py /tmp/lic.tsv /usr/share/common-licenses/Apache-2.0 app/src/main/assets/third_party_notices.txt
```

`notices.py` stops if a library has a license it doesn't know, so a new license gets reviewed.
