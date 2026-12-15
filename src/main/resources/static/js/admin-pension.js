'use strict';

// 연금복권 관리자 화면(12 6.2절): 회차 결과 목록, 격리 승인, 두 번 입력 직접 등록.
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

  function value(id) {
    return document.getElementById(id).value.trim();
  }

  async function loadResults(round) {
    const error = document.getElementById('results-error');
    const list = document.getElementById('results');
    error.classList.add('hidden');
    Ui.clear(list);
    try {
      current = (await Api.request('GET', '/admin/pension/rounds/' + encodeURIComponent(round) + '/results')).data;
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
      li.appendChild(Ui.ticket(r.first));
      li.appendChild(Ui.el('div', '보너스 ' + r.bonusDigits, 'muted'));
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
    if (!window.confirm(current.round + '회 연금복권 게시본을 이 결과로 바꿉니다. 계속할까요?')) {
      return;
    }
    button.disabled = true;
    const name = 'approve:' + result.resultId + ':' + current.publicationVersion + ':' + reason;
    try {
      await Api.request('POST', '/admin/pension/results/' + encodeURIComponent(result.resultId) + '/publication', {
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
    const first = { group: Number(value('manual-group-1')), digits: value('manual-digits-1') };
    const bonus = value('manual-bonus-1');
    const valid = Number.isInteger(first.group) && first.group >= 1 && first.group <= 5
      && /^[0-9]{6}$/.test(first.digits) && /^[0-9]{6}$/.test(bonus) && first.digits !== bonus;
    if (!valid) {
      Ui.showError(box, { message: '조는 1~5, 1등과 보너스는 서로 다른 숫자 6자리로 넣어 주세요.' });
      return;
    }
    if (Number(value('manual-group-2')) !== first.group || value('manual-digits-2') !== first.digits
        || value('manual-bonus-2') !== bonus) {
      Ui.showError(box, { message: '두 번 넣은 번호가 다릅니다. 공식 발표를 다시 확인해 주세요.' });
      return;
    }
    if (!current || String(current.round) !== roundInput.value) {
      Ui.showError(box, { message: '먼저 위에서 회차를 불러오세요.' });
      return;
    }
    const reason = value('manual-reason');
    const name = 'manual:' + current.round + ':' + first.group + first.digits + ':' + bonus + ':'
      + current.publicationVersion + ':' + reason;
    const submit = event.submitter || document.querySelector('#manual-form button[type=submit]');
    submit.disabled = true;
    try {
      await Api.request('POST', '/admin/pension/rounds/' + current.round + '/results', {
        body: { first, bonusDigits: bonus, expectedPublicationVersion: current.publicationVersion, reason },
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
});
