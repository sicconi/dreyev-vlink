# Third-party notices

Each app has its own `third_party_notices.txt` (`app/src/play/assets/` and `app/src/sideload/assets/`):
every library in its release runtime classpath, direct and indirect, with its license, plus the
models, map data and vehicle data. The app shows it in Settings > Open-source licenses.

Refresh both after changing dependencies (from the repo root):

```sh
for f in play sideload; do
  ./gradlew -q :app:dependencies --configuration ${f}ReleaseRuntimeClasspath |
    grep -o '[a-zA-Z0-9_.-]*:[a-zA-Z0-9_.-]*:[0-9][^ ()]*\( -> [^ ()]*\)\?' |
    sed 's/:\([^:]*\) -> \(.*\)$/:\2/' | sort -u > /tmp/deps.txt
  (cd /tmp && python3 -I "$OLDPWD/tools/licenses/pom_licenses.py") > /tmp/lic.tsv   # reads /tmp/deps.txt and the Gradle cache POMs
  python3 -I tools/licenses/notices.py /tmp/lic.tsv /usr/share/common-licenses/Apache-2.0 \
    app/src/$f/assets/third_party_notices.txt $([ $f = sideload ] && echo aa)
done
```

`notices.py` stops if a library has a license it doesn't know, so a new license gets reviewed.
