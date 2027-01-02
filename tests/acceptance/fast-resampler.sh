#!/usr/bin/env bash
# 受入テスト: 待受マイク変換の高速化 (fast-resampler)
# 使い方: tests/acceptance/fast-resampler.sh [AC-1|AC-2|AC-3|AC-4]
#   引数なしは AC-1〜AC-4 をすべて確かめる。AC-5・AC-6 は手動のため対象外。
#   合格したときだけ "AC-<n> PASS" を出して 0 で終わる。それ以外は "AC-<n> FAIL: 理由" を出して非 0。
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT" || exit 2

: "${JAVA_HOME:=$HOME/.sdkman/candidates/java/21.0.2-open}"
: "${ANDROID_HOME:=$HOME/Library/Android/sdk}"
export JAVA_HOME ANDROID_HOME

APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
LINT_XML="$ROOT/app/build/reports/lint-results-debug.xml"
TEST_RESULTS="$ROOT/app/build/test-results/testDebugUnitTest"
TMP="$(mktemp -d)" || exit 2
RESTORE_PENDING=0
DEXDUMP="$(ls -d "$ANDROID_HOME"/build-tools/*/ 2>/dev/null | sort -V | tail -n 1)dexdump"

# EXIT 時に後始末する。AC-3 の途中で止まっても、プロパティなしのビルドに戻す。
restore_default() {
  if ./gradlew :app:assembleDebug >"$TMP/restore.log" 2>&1; then
    RESTORE_PENDING=0
    return 0
  fi
  return 1
}

cleanup() {
  local rc=$?
  if [ "$RESTORE_PENDING" = 1 ]; then
    if ! restore_default; then
      echo "AC-3 FAIL: プロパティなしのビルドへの復元に失敗(末尾を表示)"
      tail -n 40 "$TMP/restore.log"
      rc=1
    fi
  fi
  rm -rf "$TMP"
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# Gradle を実行する。出力は一時ファイルに入れ、標準出力は埋めない。
run_gradle() {
  local label="$1"; shift
  local log="$TMP/$label.log"
  ./gradlew "$@" >"$log" 2>&1
}

# 失敗を報告する。第 3 引数にログを渡すと、その末尾を出す。
fail() {
  echo "$1 FAIL: $2"
  if [ -n "${3:-}" ] && [ -f "$3" ]; then
    echo "--- 末尾 ---"
    tail -n 40 "$3"
  fi
  return 1
}

# APK の dexdump を読み、AndroidMic24kCapture とその内部クラスの節を数える。
# 完全な記述子で判定する(部分一致にしない)。
scan_apk() {
  [ -x "$DEXDUMP" ] || return 2
  [ -f "$APK" ] || return 3
  "$DEXDUMP" -d "$APK" >"$TMP/dex.txt" 2>"$TMP/dex.err" || return 4
  LC_ALL=C awk '
    /^  Class descriptor  : / {
      d = $0
      sub(/^  Class descriptor  : '\''/, "", d)
      sub(/'\''$/, "", d)
      name = d
      inT = (d ~ /^Ljp\/nuits\/muse\/audio\/AndroidMic24kCapture(\$.*)?;$/)
      if (inT) sections++
      next
    }
    inT && index($0, "Ljp/nuits/echomuse/audio/FastPcm16To24;") > 0 { fast++ }
    inT && index($0, "Ljp/nuits/muse/rtc/Pcm16To24;") > 0 { sdk++; sdksec[name] = 1 }
    END {
      print "sections=" sections + 0
      print "fast=" fast + 0
      print "sdk=" sdk + 0
      for (n in sdksec) print "sdksec=" n
    }
  ' "$TMP/dex.txt" >"$TMP/scan.txt"
}

scan_value() { grep "^$1=" "$TMP/scan.txt" | head -n 1 | cut -d= -f2-; }

ac1() {
  run_gradle ac1 :app:testDebugUnitTest --rerun --tests '*FastPcm16To24AcceptanceTest' || {
    if grep -qs "ClassNotFoundException" "$TEST_RESULTS"/*.xml; then
      fail AC-1 "FastPcm16To24 がまだない(テストが ClassNotFoundException で落ちる)" "$TMP/ac1.log"
    else
      fail AC-1 "FastPcm16To24 のユニットテストが失敗した" "$TMP/ac1.log"
    fi
    return 1
  }
  echo "AC-1 PASS"
}

ac2() {
  run_gradle ac2 :app:assembleDebug || { fail AC-2 "assembleDebug が失敗した" "$TMP/ac2.log"; return 1; }
  scan_apk; local rc=$?
  if [ $rc -ne 0 ]; then fail AC-2 "APK を調べられない(dexdump または APK の問題、rc=$rc)"; return 1; fi
  local sections sdk fast
  sections="$(scan_value sections)"; sdk="$(scan_value sdk)"; fast="$(scan_value fast)"
  if [ "$sections" -eq 0 ]; then
    fail AC-2 "対象の節(AndroidMic24kCapture)が APK に1つもない"; return 1
  fi
  if [ "$sdk" -gt 0 ]; then
    fail AC-2 "SDK の Ljp/nuits/muse/rtc/Pcm16To24; を参照する節が残っている: $(grep '^sdksec=' "$TMP/scan.txt" | cut -d= -f2- | tr '\n' ' ')"
    return 1
  fi
  if [ "$fast" -eq 0 ]; then
    fail AC-2 "対象の節が Ljp/nuits/echomuse/audio/FastPcm16To24; を参照していない"; return 1
  fi
  echo "AC-2 PASS"
}

ac3() {
  RESTORE_PENDING=1
  # (a) プロパティなしの APK では FastPcm16To24 を参照する
  run_gradle ac3-default :app:assembleDebug || { fail AC-3 "プロパティなしの assembleDebug が失敗した" "$TMP/ac3-default.log"; return 1; }
  scan_apk; local rc=$?
  if [ $rc -ne 0 ]; then fail AC-3 "(a) APK を調べられない(rc=$rc)"; return 1; fi
  if [ "$(scan_value sections)" -eq 0 ] || [ "$(scan_value fast)" -eq 0 ]; then
    fail AC-3 "(a) プロパティなしの APK で対象の節が FastPcm16To24 を参照していない"; return 1
  fi
  # (b) -PfastResamplerSdk=none の APK では SDK の Pcm16To24 だけを参照する
  run_gradle ac3-none -PfastResamplerSdk=none :app:assembleDebug || { fail AC-3 "-PfastResamplerSdk=none の assembleDebug が失敗した" "$TMP/ac3-none.log"; return 1; }
  scan_apk; rc=$?
  if [ $rc -ne 0 ]; then fail AC-3 "(b) APK を調べられない(rc=$rc)"; return 1; fi
  if [ "$(scan_value sections)" -eq 0 ] || [ "$(scan_value sdk)" -eq 0 ] || [ "$(scan_value fast)" -ne 0 ]; then
    fail AC-3 "(b) none の APK で対象の節が SDK の Pcm16To24 だけを参照していない"; return 1
  fi
  # 後始末: プロパティなしのビルドに戻してから合格を出す
  restore_default || { fail AC-3 "プロパティなしのビルドへの復元に失敗した" "$TMP/restore.log"; return 1; }
  echo "AC-3 PASS"
}

ac4() {
  run_gradle ac4 :app:testDebugUnitTest --rerun :app:lintDebug :app:assembleDebug || { fail AC-4 "test / lint / assemble のどれかが失敗した" "$TMP/ac4.log"; return 1; }
  if [ ! -f "$LINT_XML" ]; then fail AC-4 "lint-results-debug.xml がない"; return 1; fi
  local errors
  errors="$(grep -c 'severity="Error"' "$LINT_XML" || true)"
  if [ "${errors:-0}" -ne 0 ]; then fail AC-4 "lint の Error が ${errors} 件ある"; return 1; fi
  echo "AC-4 PASS"
}

run_one() {
  case "$1" in
    AC-1) ac1 ;;
    AC-2) ac2 ;;
    AC-3) ac3 ;;
    AC-4) ac4 ;;
    AC-5|AC-6) echo "$1 は手動の条件のため、このスクリプトでは確かめない" >&2; return 2 ;;
    *) echo "不明な条件: $1" >&2; return 2 ;;
  esac
}

if [ $# -eq 0 ]; then
  status=0
  for ac in AC-1 AC-2 AC-3 AC-4; do
    run_one "$ac" || status=1
  done
  exit $status
fi

status=0
for ac in "$@"; do
  run_one "$ac" || status=$?
done
exit $status
