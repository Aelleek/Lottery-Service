'use strict';

document.addEventListener('DOMContentLoaded', async () => {
  await Ui.header();
  const roundInput = document.getElementById('round');
  let current = null;
  const keys = new Map();

  function keyFor(name) {
    if (!keys.has(name)) {
      keys.set(name, Api.newKey());
    }
    return keys.get(name);
  }

  function parseNumbers(text) {
    const numbers = text.split(/[\s,]+/).filter((v) => v !== '').map(Number);
    if (numbers.length !== 6 || numbers.some((n) => !Number.isInteger(n) || n < 1 || n > 45)
        || new Set(numbers).size !== 6) {
      return null;
    }
    return numbers.slice().sort((a, b) => a - b);
  }

  document.getElementById('auth-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const box = document.getElementById('auth-result');
    const value = document.getElementById('code').value.trim();
    const body = /^[0-9]{6}$/.test(value) ? { code: value } : { recoveryCode: value };
    const submit = event.submitter || document.querySelector('#auth-form button');
    submit.disabled = true;
    try {
      const res = await Api.request('POST', '/admin/session', { body });
      // 서버가 세션 ID를 바꿨으므로 응답의 새 토큰을 바로 쓴다. 세션을 다시 읽지 않는다.
      Api.setCsrfToken(res.data.csrfToken);
      Ui.clear(box);
      box.classList.remove('hidden');
      box.appendChild(Ui.el('div', '인증했습니다. ' + Ui.time(res.data.expiresAt) + '까지 쓸 수 있습니다.', 'notice'));
    } catch (e) {
      Ui.showError(box, e);
    } finally {
      document.getElementById('code').value = '';
      submit.disabled = false;
    }
  });

  async function loadResults(round) {
    const error = document.getElementById('results-error');
    const list = document.getElementById('results');
    error.classList.add('hidden');
    Ui.clear(list);
    try {
      current = (await Api.request('GET', '/admin/rounds/' + encodeURIComponent(round) + '/draw-results')).data;
    } catch (e) {
      current = null;
      Ui.showError(error, e);
      return;
    }
    document.getElementById('version-info').textContent =
      current.round + '회 · 게시 버전 ' + current.publicationVersion;
    current.results.forEach((r) => {
      const li = Ui.el('li');
      li.appendChild(Ui.el('div', 'revision ' + r.revision + ' · ' + r.state + ' · ' + r.source
        + (r.source === 'MANUAL' && !r.apiConfirmedAt ? ' · 공식 결과 확인 전' : '')));
      li.appendChild(Ui.balls(r.numbers, r.bonus));
      if (r.state === 'QUARANTINED') {
        const row = Ui.el('div', null, 'row');
        const reason = Ui.el('input');
        reason.type = 'text';
        reason.maxLength = 500;
        reason.placeholder = '승인 사유';
        reason.setAttribute('aria-label', '승인 사유');
        const approve = Ui.el('button', '이 결과로 승인');
        approve.type = 'button';
        approve.addEventListener('click', () => approveResult(r, reason.value, approve));
        row.appendChild(reason);
        row.appendChild(approve);
        li.appendChild(row);
      }
      list.appendChild(li);
    });
  }

  async function approveResult(result, reason, button) {
    const error = document.getElementById('results-error');
    if (!reason.trim()) {
      Ui.showError(error, { message: '사유를 적어 주세요.' });
      return;
    }
    if (!window.confirm(current.round + '회 게시본을 이 결과로 바꿉니다. 계속할까요?')) {
      return;
    }
    button.disabled = true;
    const name = 'approve:' + result.resultId + ':' + current.publicationVersion + ':' + reason;
    try {
      await Api.request('POST', '/admin/draw-results/' + result.resultId + '/publication', {
        body: { expectedPublicationVersion: current.publicationVersion, reason },
        headers: { 'Idempotency-Key': keyFor(name) }
      });
      keys.delete(name);
      await loadResults(current.round);
    } catch (e) {
      if (!e.retryable) {
        keys.delete(name);
      }
      button.disabled = false;
      if (e.status === 409) {
        await loadResults(current.round);
      }
      Ui.showError(error, e);
    }
  }

  document.getElementById('round-form').addEventListener('submit', (event) => {
    event.preventDefault();
    loadResults(roundInput.value);
  });

  document.getElementById('manual-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const box = document.getElementById('manual-result');
    const first = parseNumbers(document.getElementById('manual-numbers-1').value);
    const second = parseNumbers(document.getElementById('manual-numbers-2').value);
    const bonus1 = Number(document.getElementById('manual-bonus-1').value);
    const bonus2 = Number(document.getElementById('manual-bonus-2').value);
    const reason = document.getElementById('manual-reason').value;
    if (!first || !second || !Number.isInteger(bonus1) || bonus1 < 1 || bonus1 > 45 || first.includes(bonus1)) {
      Ui.showError(box, { message: '1~45 사이의 서로 다른 번호 6개와, 그 번호에 없는 보너스를 넣어 주세요.' });
      return;
    }
    if (first.join(',') !== second.join(',') || bonus1 !== bonus2) {
      Ui.showError(box, { message: '두 번 넣은 번호가 다릅니다. 공식 발표를 다시 확인해 주세요.' });
      return;
    }
    if (!current || !roundInput.value) {
      Ui.showError(box, { message: '먼저 위에서 회차를 불러오세요.' });
      return;
    }
    const name = 'manual:' + current.round + ':' + first.join(',') + ':' + bonus1 + ':' + current.publicationVersion
      + ':' + reason;
    const submit = event.submitter || document.querySelector('#manual-form button[type=submit]');
    submit.disabled = true;
    try {
      await Api.request('POST', '/admin/rounds/' + current.round + '/draw-results', {
        body: { numbers: first, bonus: bonus1, expectedPublicationVersion: current.publicationVersion, reason },
        headers: { 'Idempotency-Key': keyFor(name) }
      });
      keys.delete(name);
      Ui.clear(box);
      box.classList.remove('hidden');
      box.appendChild(Ui.el('div', '등록하고 게시했습니다.', 'notice'));
      await loadResults(current.round);
    } catch (e) {
      if (!e.retryable) {
        keys.delete(name);
      }
      if (e.status === 409) {
        await loadResults(current.round);
      }
      Ui.showError(box, e);
    } finally {
      submit.disabled = false;
    }
  });

  document.getElementById('stats-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const error = document.getElementById('stats-error');
    const table = document.getElementById('stats');
    error.classList.add('hidden');
    Ui.clear(table);
    try {
      const params = new URLSearchParams({
        from: document.getElementById('from').value,
        to: document.getElementById('to').value
      });
      const stats = (await Api.request('GET', '/admin/stats/daily?' + params)).data;
      const head = Ui.el('tr');
      ['날짜', '새 회원', '활동 회원', '추천 성공', '추천 세트', '구매 등록'].forEach((h) => head.appendChild(Ui.el('th', h)));
      table.appendChild(head);
      stats.days.forEach((d) => {
        const tr = Ui.el('tr');
        [d.date, d.newMembers, d.activeMembers, d.recommendationSuccesses, d.generatedSets, d.purchaseCombinations]
          .forEach((v) => tr.appendChild(Ui.el('td', v)));
        table.appendChild(tr);
      });
      table.classList.remove('hidden');
    } catch (e) {
      Ui.showError(error, e);
    }
  });
});
