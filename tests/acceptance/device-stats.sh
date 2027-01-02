#!/usr/bin/env bash
# 受入テスト: 端末の状態の表示 (device-stats)
# 使い方: tests/acceptance/device-stats.sh [AC-1|AC-2|AC-3|AC-4|AC-5]
#   引数なしは AC-1〜AC-5 をすべて確かめる。AC-6 は手動のため対象外。
#   合格したときだけ "AC-<n> PASS" を出して 0 で終わる。それ以外は "AC-<n> FAIL: 理由" を出して非 0。
#   理由の「機能がない」は、実装がないことによる失敗。「準備の失敗」は環境の問題(テストの失敗ではない)。
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT" || exit 2

: "${JAVA_HOME:=$HOME/.sdkman/candidates/java/21.0.2-open}"
: "${ANDROID_HOME:=$HOME/Library/Android/sdk}"
export JAVA_HOME ANDROID_HOME

CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
SITE_SRC="$ROOT/app/src/main/assets/tm-tama-friends"
PROBE="$ROOT/tests/acceptance/device-stats.page.js"
TEST_RESULTS="$ROOT/app/build/test-results/testDebugUnitTest"
LINT_XML="$ROOT/app/build/reports/lint-results-debug.xml"
TMP="$(mktemp -d)" || exit 2
trap 'rm -rf "$TMP"' EXIT
trap 'exit 130' INT TERM

# 偽物を入れるひな形。__MODE__(normal / none / throw / broken)と __RUN__ を sed で置き換える。
# 天気の fetch は open-meteo の形で返す。EchoDevice は mode に応じて用意する。
cat >"$TMP/fake.tpl" <<'EOF'
<script>
(function () {
  window.__RUN = '__RUN__';
  window.__calls = 0;
  window.__errors = 0;
  window.addEventListener('error', function () { window.__errors++; });
  window.addEventListener('unhandledrejection', function () { window.__errors++; });
  var MODE = '__MODE__';
  if (MODE === 'normal') {
    window.EchoDevice = { stats: function () {
      window.__calls++;
      return JSON.stringify({ cpuState: 'ok', cpu: 10 * window.__calls, memFree: 297795584, memTotal: 1021313024,
        diskFree: 3115000000, diskTotal: 4000000000, cpuTemp: 59.8, skinTemp: 38.3 });
    } };
  } else if (MODE === 'throw') {
    window.EchoDevice = { stats: function () { window.__calls++; throw new Error('fake'); } };
  } else if (MODE === 'broken') {
    window.EchoDevice = { stats: function () { window.__calls++; return '{broken'; } };
  }
  function pad(v) { return String(v).padStart(2, '0'); }
  window.fetch = function () {
    var days = [], codes = [], hi = [], lo = [], rain = [];
    var d = new Date();
    for (var i = 0; i < 7; i++) {
      var x = new Date(d.getFullYear(), d.getMonth(), d.getDate() + i);
      days.push(x.getFullYear() + '-' + pad(x.getMonth() + 1) + '-' + pad(x.getDate()));
      codes.push(1); hi.push(10); lo.push(2); rain.push(0);
    }
    var body = { current: { temperature_2m: 5, weather_code: 1 },
      daily: { time: days, weather_code: codes, temperature_2m_max: hi, temperature_2m_min: lo,
        precipitation_probability_max: rain } };
    return Promise.resolve({ json: function () { return Promise.resolve(body); } });
  };
})();
</script>
EOF

# Gradle の結果を集める。出力は一時ファイルへ入れ、標準出力は埋めない。
run_gradle() {
  local label="$1"; shift
  ./gradlew "$@" >"$TMP/$label.log" 2>&1
}

fail() { echo "$1 FAIL: $2"; return 1; }

# Kotlin の受入テスト(AC-1・AC-2)。引数は ac1 か ac2。
gradle_ac() {
  local ac="$1" n="${1#ac}" xml msg rc
  rm -f "$TEST_RESULTS"/TEST-*DeviceStatsAcceptanceTest.xml 2>/dev/null
  run_gradle "$ac" :app:testDebugUnitTest --rerun --tests "*DeviceStatsAcceptanceTest.$ac*"
  rc=$?
  if [ "$rc" -eq 0 ]; then echo "AC-$n PASS"; return 0; fi
  xml="$(ls "$TEST_RESULTS"/TEST-*DeviceStatsAcceptanceTest.xml 2>/dev/null | head -n 1)"
  if [ -z "$xml" ]; then
    fail "AC-$n" "準備の失敗: テストが実行されなかった(コンパイルなど。末尾を下に表示)"
    tail -n 30 "$TMP/$ac.log"
    return 1
  fi
  msg="$(grep -o 'message="[^"]*"' "$xml" | head -n 1 | cut -c1-400)"
  if printf '%s' "$msg" | grep -q 'FEATURE_MISSING'; then
    fail "AC-$n" "機能がない: $msg"
  else
    fail "AC-$n" "テストが失敗した(実装の不具合): $msg"
  fi
}

# 1 回の headless Chrome 実行。$1 = 実行 ID(3, 4-1, …)、$2 = EchoDevice の mode。
# 結果は $TMP/res-<ID>.json に書く(prep があれば準備の失敗)。
page_run() {
  local id="$1" mode="$2"
  local dir="$TMP/site-$id" prof="$TMP/profile-$id" res="$TMP/res-$id.json" dom="$TMP/dom-$id.html"
  prep_fail() {
    python3 -I -c 'import json,sys; print(json.dumps({"run": sys.argv[1], "prep": sys.argv[2], "checks": []}, ensure_ascii=False))' \
      "$id" "$1" >"$res"
  }
  if [ ! -x "$CHROME" ]; then prep_fail "Chrome が見つからない: $CHROME"; return 0; fi
  if ! cp -R "$SITE_SRC" "$dir"; then prep_fail "アセットの複製に失敗"; return 0; fi
  sed -e "s/__MODE__/$mode/" -e "s/__RUN__/$id/" "$TMP/fake.tpl" >"$TMP/fake-$id.html"
  if ! python3 -I - "$dir/index.html" "$TMP/fake-$id.html" "$PROBE" <<'PY'
import sys
idx, fake, probe = sys.argv[1:4]
html = open(idx, encoding='utf-8').read()
fake_s = open(fake, encoding='utf-8').read()
probe_s = open(probe, encoding='utf-8').read()
i = html.index('<script>')
html = html[:i] + fake_s + html[i:]
j = html.rindex('</body>')
html = html[:j] + '<script>\n' + probe_s + '\n</script>\n' + html[j:]
open(idx, 'w', encoding='utf-8').write(html)
PY
  then prep_fail "検査用の注入に失敗"; return 0; fi
  "$CHROME" --headless=new --disable-gpu --allow-file-access-from-files --no-first-run \
    --user-data-dir="$prof" --window-size=788,481 --virtual-time-budget=40000 \
    --dump-dom "file://$dir/index.html" >"$dom" 2>"$TMP/chrome-$id.err"
  python3 -I - "$dom" "$res" "$id" <<'PY'
import sys, re, base64, json
dom, res, run = sys.argv[1:4]
try:
    s = open(dom, encoding='utf-8', errors='replace').read()
    m = re.search(r'<pre id="__result">([^<]*)</pre>', s)
    if not m:
        raise ValueError('結果の行がない(検査が終わる前に Chrome が終わった、または起動に失敗)')
    data = json.loads(base64.b64decode(m.group(1)).decode('utf-8'))
except Exception as e:
    data = {'run': run, 'prep': '結果が読めない: %s' % e, 'checks': []}
json.dump(data, open(res, 'w', encoding='utf-8'), ensure_ascii=False)
PY
}

# 結果ファイルから AC-n の判定を出す。$1 = AC-n、残り = 結果ファイル。
summarize() {
  local ac="$1"; shift
  python3 -I - "$ac" "$@" <<'PY'
import sys, json
ac = sys.argv[1]
files = sys.argv[2:]
prep, checks, bad_files = [], [], []
for f in files:
    try:
        d = json.load(open(f, encoding='utf-8'))
    except Exception:
        bad_files.append(f)
        continue
    if d.get('prep'):
        prep.append('%s: %s' % (d.get('run'), d['prep']))
    checks += [c for c in d.get('checks', []) if c.get('ac') == ac]
if prep:
    print('%s FAIL: 準備の失敗: %s' % (ac, '; '.join(prep)))
    sys.exit(1)
if bad_files or not checks:
    print('%s FAIL: 結果が読めない(検査が走らなかった)' % ac)
    sys.exit(1)
bad = [c for c in checks if not c.get('ok')]
if bad:
    c = bad[0]
    print('%s FAIL: %s: %s' % (ac, c.get('name'), c.get('msg')))
    sys.exit(1)
print('%s PASS' % ac)
PY
}

ac5() {
  run_gradle ac5 :app:testDebugUnitTest --rerun :app:lintDebug :app:assembleDebug
  local rc=$?
  if [ "$rc" -ne 0 ]; then
    if grep -q 'FEATURE_MISSING' "$TEST_RESULTS"/TEST-*.xml 2>/dev/null; then
      fail AC-5 "機能がない: 新しい受入テストが落ちている(FEATURE_MISSING)"
    else
      fail AC-5 "test / lint / assemble のどれかが失敗した(末尾を下に表示)"
      tail -n 30 "$TMP/ac5.log"
    fi
    return 1
  fi
  if [ ! -f "$LINT_XML" ]; then fail AC-5 "lint-results-debug.xml がない"; return 1; fi
  local errors
  errors="$(grep -c 'severity="Error"' "$LINT_XML" || true)"
  if [ "${errors:-0}" -ne 0 ]; then fail AC-5 "lint の Error が ${errors} 件ある"; return 1; fi
  echo "AC-5 PASS"
}

run_one() {
  case "$1" in
    AC-1) gradle_ac ac1 ;;
    AC-2) gradle_ac ac2 ;;
    AC-3)
      page_run 3 normal
      summarize AC-3 "$TMP/res-3.json"
      ;;
    AC-4)
      page_run 4-1 normal
      page_run 4-2 normal
      page_run 4-3 normal
      page_run 4-4 normal
      page_run 4-5a none
      page_run 4-5b throw
      page_run 4-5c broken
      summarize AC-4 "$TMP/res-4-1.json" "$TMP/res-4-2.json" "$TMP/res-4-3.json" "$TMP/res-4-4.json" \
        "$TMP/res-4-5a.json" "$TMP/res-4-5b.json" "$TMP/res-4-5c.json"
      ;;
    AC-5) ac5 ;;
    AC-6) echo "AC-6 は手動の条件のため、このスクリプトでは確かめない" >&2; return 2 ;;
    *) echo "不明な条件: $1" >&2; return 2 ;;
  esac
}

if [ $# -eq 0 ]; then
  set -- AC-1 AC-2 AC-3 AC-4 AC-5
fi

status=0
for ac in "$@"; do
  run_one "$ac" || status=1
done
exit $status
