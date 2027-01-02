// 受入テスト device-stats の検査用 JS。tests/acceptance/device-stats.sh が、複製した index.html の末尾に入れる。
// 実際の index.html には入らない。時刻は仮想時間。T0 からの相対時刻で手順を進める。
// 結果は最後に <pre id="__result"> へ Base64(JSON) で書く。
(function () {
  var RUN = window.__RUN;
  var checks = [];
  var prep = '';
  var T0 = 0;
  var now = 0;

  function expect(ac, name, cond, msg) {
    checks.push({ ac: ac, name: name, ok: !!cond, msg: cond ? '' : String(msg) });
  }
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  async function until(t) { if (t > now) { await sleep(t - now); now = t; } }
  async function at(rel) { await until(T0 + rel); }
  function $(sel) { return document.querySelector(sel); }
  function opened(sel) { var e = $(sel); return !!(e && e.classList.contains('open')); }
  function tap(sel) { var e = $(sel); if (e) e.click(); }
  function valueOf(i) {
    var s = document.querySelectorAll('#stats .stat')[i];
    var v = s && s.querySelector('.value');
    return v ? v.textContent : null;
  }
  function calls() { return window.__calls || 0; }
  function missingMsg(sel) { return $(sel) ? '開かない' : '機能がない: ' + sel + ' がない'; }

  function finish() {
    var json = JSON.stringify({ run: RUN, prep: prep, checks: checks });
    var b64 = btoa(unescape(encodeURIComponent(json)));
    var pre = document.createElement('pre');
    pre.id = '__result';
    pre.textContent = b64;
    document.body.appendChild(pre);
  }

  // ---- AC-3: statsView を直接呼ぶ(同期) ----
  function runAc3() {
    var ac = 'AC-3';
    if (typeof statsView !== 'function') {
      expect(ac, 'statsView', false, '機能がない: statsView がない');
      return;
    }
    function item(label, value, sub, pct) { return { label: label, value: value, sub: sub, pct: pct }; }
    function empty(label) { return item(label, '—', '', null); }
    function norm(x) {
      return [x.label, x.value, x.sub, x.pct === undefined ? 'undef' : x.pct];
    }
    function call(s) {
      try { return statsView(s); } catch (e) { return { error: String(e) }; }
    }
    function cmp(name, got, want) {
      if (!Array.isArray(got) || got.length !== 4) {
        expect(ac, name, false, '4件でない: ' + JSON.stringify(got));
        return;
      }
      var g = JSON.stringify(got.map(norm));
      var w = JSON.stringify(want.map(norm));
      expect(ac, name, g === w, '期待 ' + w + ' 実際 ' + g);
    }
    function input(o) {
      var r = {
        cpuState: 'ok', cpu: 27,
        memFree: 297795584, memTotal: 1021313024,
        diskFree: 3115000000, diskTotal: 4000000000,
        cpuTemp: 59.8, skinTemp: 38.3
      };
      for (var k in o) r[k] = o[k];
      return r;
    }
    var want31 = [
      item('CPU', '27%', '全体の使用率', 27),
      item('メモリ', '71%', '空き 284 MB / 974 MB', 71),
      item('ディスク', '22%', '空き 2.9 GB / 3.7 GB', 22),
      item('温度', '60℃', '表面 38℃', 60)
    ];
    function replace(index, it) {
      var w = want31.slice();
      w[index] = it;
      return w;
    }

    // 3-1 正常
    cmp('3-1 正常', call(input({})), want31);

    // 3-2 一部 null
    cmp('3-2a warming と null', call(input({ cpuState: 'warming', cpu: null, memFree: null, memTotal: null, cpuTemp: null })), [
      item('CPU', '計測中', '全体の使用率', null),
      empty('メモリ'),
      item('ディスク', '22%', '空き 2.9 GB / 3.7 GB', 22),
      item('温度', '—', '表面 38℃', null)
    ]);
    cmp('3-2b unavailable は cpu を使わない', call(input({ cpuState: 'unavailable' })), replace(0, empty('CPU')));
    cmp('3-2c skinTemp が null', call(input({ skinTemp: null })), replace(3, item('温度', '60℃', '', 60)));

    // 3-3 異常値。変えていない項目は 3-1 と同じ
    cmp('3-3a cpu 150 は 100', call(input({ cpu: 150 })), replace(0, item('CPU', '100%', '全体の使用率', 100)));
    cmp('3-3b cpu -5 は 0', call(input({ cpu: -5 })), replace(0, item('CPU', '0%', '全体の使用率', 0)));
    cmp('3-3c memFree > memTotal', call(input({ memFree: 2000, memTotal: 1000 })), replace(1, empty('メモリ')));
    cmp('3-3d diskFree < 0', call(input({ diskFree: -1 })), replace(2, empty('ディスク')));
    cmp('3-3e memTotal 0', call(input({ memTotal: 0 })), replace(1, empty('メモリ')));
    cmp('3-3f cpuTemp 120 は 100 に収める', call(input({ cpuTemp: 120 })), replace(3, item('温度', '120℃', '表面 38℃', 100)));
    cmp('3-3g free == total は有効', call(input({ memFree: 1021313024 })), replace(1, item('メモリ', '0%', '空き 974 MB / 974 MB', 0)));

    // 3-4 全体が null、または object でない
    var allEmpty = [empty('CPU'), empty('メモリ'), empty('ディスク'), empty('温度')];
    cmp('3-4a s が null', call(null), allEmpty);
    cmp('3-4b s が文字列', call('abc'), allEmpty);
    cmp('3-4c s が undefined', call(undefined), allEmpty);
  }

  // ---- AC-4: ページの動き(非同期) ----
  async function runAc4() {
    var ac = 'AC-4';
    if (window.innerWidth !== 788 || window.innerHeight !== 394) {
      prep = 'innerWidth=' + window.innerWidth + ' innerHeight=' + window.innerHeight +
        '(期待は 788 x 394。--window-size=788,481 の headless Chrome で確かめる)';
      return;
    }
    if (typeof window.setSchedule === 'function') {
      window.setSchedule({ state: 'ok', events: [{ title: '予定', start: Date.now() + 3600000, end: Date.now() + 7200000, allDay: false }] });
    }
    await until(500);
    T0 = 500;
    now = 500;

    if (RUN === '4-1') {
      tap('#clockCard');
      await at(0); expect(ac, '4-1 開く', opened('#stats'), missingMsg('#stats'));
      await at(500); var c1 = calls();
      await at(1000);
      var r = $('#stats') ? $('#stats').getBoundingClientRect() : null;
      expect(ac, '4-1 位置 24/20/275', r && Math.abs(r.left - 24) <= 1 && Math.abs(r.top - 20) <= 1 && Math.abs(r.height - 275) <= 1,
        'rect=' + JSON.stringify(r));
      var labels = Array.prototype.map.call(document.querySelectorAll('#stats .stat .label'), function (e) { return e.textContent; });
      expect(ac, '4-1 項目の順', JSON.stringify(labels) === JSON.stringify(['CPU', 'メモリ', 'ディスク', '温度']), JSON.stringify(labels));
      await at(2500);
      var v1 = valueOf(0);
      expect(ac, '4-1 2.5秒で直近の戻り値', v1 === (10 * calls()) + '%', '表示 ' + v1 + ' 呼び出し ' + calls());
      await at(4500);
      var c2 = calls();
      var v2 = valueOf(0);
      expect(ac, '4-1 呼び出しは 0.5〜4.5秒に2回', c2 - c1 === 2, '回数 ' + (c2 - c1));
      expect(ac, '4-1 4.5秒で直近の戻り値', v2 === (10 * c2) + '%', '表示 ' + v2 + ' 呼び出し ' + c2);
      expect(ac, '4-1 表示が更新される', v1 !== v2, '2.5秒と4.5秒の表示が同じ ' + v1);
    }

    if (RUN === '4-2') {
      tap('#clockCard');
      await at(100); expect(ac, '4-2 開く', opened('#stats'), missingMsg('#stats'));
      await at(3000); tap('#stats');
      await at(3100); expect(ac, '4-2 パネルのタップで閉じる', !opened('#stats'), '閉じない');
      var c3 = calls();
      await at(9900); expect(ac, '4-2 閉じた後(3〜9.9秒)は呼ばない', calls() === c3, '回数 ' + c3 + ' → ' + calls());
      await at(10000); tap('#clockCard');
      await at(10100); expect(ac, '4-2 開き直す', opened('#stats'), '開かない');
      await at(10500); var ca = calls();
      await at(14500); var cb = calls();
      expect(ac, '4-2 開き直した後は 0.5〜4.5秒に2回', cb - ca === 2, '回数 ' + (cb - ca));
      await at(21000); expect(ac, '4-2 21秒でも open(前の20秒タイマーが残っていない)', opened('#stats'), '閉じている');
      await at(22000); tap('#clockCard');
      await at(22100); expect(ac, '4-2 時計の2回目で閉じる', !opened('#stats'), '閉じない');
      var cc = calls();
      await at(32100); expect(ac, '4-2 閉じた後(22〜32秒)は呼ばない', calls() === cc, '回数 ' + cc + ' → ' + calls());
    }

    if (RUN === '4-3') {
      tap('#clockCard');
      await at(100); expect(ac, '4-3 開く', opened('#stats'), missingMsg('#stats'));
      await at(19500); expect(ac, '4-3 19.5秒でも open', opened('#stats'), '閉じている');
      await at(20500); expect(ac, '4-3 20.5秒で閉じる', !opened('#stats'), '閉じない');
      var cA = calls();
      await at(26000); expect(ac, '4-3 閉じた後は呼ばない', calls() === cA, '回数 ' + cA + ' → ' + calls());
    }

    if (RUN === '4-4') {
      var up = $('#upnext');
      if (!up || !up.classList.contains('show')) {
        prep = '#upnext が show になっていない(予定の前提が満たせない)';
        return;
      }
      tap('#clockCard');
      await at(100); expect(ac, '4-4 開く', opened('#stats'), missingMsg('#stats'));
      await at(1000); tap('#weather');
      await at(1100);
      expect(ac, '4-4a 天気を開くと #week が開く', opened('#week'), '#week が開かない');
      expect(ac, '4-4a 天気を開くと #stats は閉じる', !opened('#stats'), '#stats が閉じない');
      var cA2 = calls();
      await at(6100); expect(ac, '4-4a 閉じた後は呼ばない', calls() === cA2, '回数 ' + cA2 + ' → ' + calls());
      await at(7000); tap('#clockCard');
      await at(7100);
      expect(ac, '4-4b 時計で開くと #week は閉じる', !opened('#week'), '#week が閉じない');
      expect(ac, '4-4b 時計で #stats が開く', opened('#stats'), '#stats が開かない');
      await at(8000); tap('#upnext');
      await at(8100);
      expect(ac, '4-4c 予定で #agenda が開く', opened('#agenda'), '#agenda が開かない');
      expect(ac, '4-4c 予定で #stats は閉じる', !opened('#stats'), '#stats が閉じない');
      var cB = calls();
      await at(13100); expect(ac, '4-4c 閉じた後は呼ばない', calls() === cB, '回数 ' + cB + ' → ' + calls());
    }

    if (RUN === '4-5a' || RUN === '4-5b' || RUN === '4-5c') {
      tap('#clockCard');
      await at(2500);
      expect(ac, '4-5 開く', opened('#stats'), missingMsg('#stats'));
      expect(ac, '4-5 CPU の表示は —', valueOf(0) === '—', '表示 ' + valueOf(0));
      expect(ac, '4-5 error と unhandledrejection が 0', (window.__errors || 0) === 0, '回数 ' + window.__errors);
      await at(3000); tap('#clockCard');
      await at(3100);
      expect(ac, '4-5 閉じる', !opened('#stats'), '閉じない');
      var cZ = calls();
      await at(6000);
      expect(ac, '4-5 閉じた後は呼ばない', calls() === cZ, '回数 ' + cZ + ' → ' + calls());
      expect(ac, '4-5 閉じた後も error が 0', (window.__errors || 0) === 0, '回数 ' + window.__errors);
    }
  }

  (async function () {
    try {
      if (RUN === '3') {
        runAc3();
      } else {
        await runAc4();
      }
    } catch (e) {
      checks.push({ ac: RUN === '3' ? 'AC-3' : 'AC-4', name: 'probe', ok: false, msg: 'probe 例外: ' + e });
    } finally {
      finish();
    }
  })();
})();
