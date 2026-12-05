'use strict';

document.addEventListener('DOMContentLoaded', async () => {
  const state = await Ui.header();
  const list = document.getElementById('records');
  const info = document.getElementById('page-info');
  const listError = document.getElementById('list-error');
  const more = document.getElementById('more');
  const roundInput = document.getElementById('round');
  const purchasedInput = document.getElementById('purchased');
  let cursor = null;
  let query = {};
  let generation = 0;
  const pendingKeys = new Map();

  if (!state || state.kind !== 'MEMBER') {
    info.textContent = state ? '로그인하면 내 기록을 볼 수 있습니다.' : '로그인 상태를 확인하지 못했습니다. 잠시 뒤 새로고침해 주세요.';
    document.getElementById('register').classList.add('hidden');
    return;
  }

  function evaluationText(e) {
    switch (e.state) {
      case 'NOT_PUBLISHED': return '발표 전';
      case 'DELAYED': return '결과 확인 중';
      case 'PENDING': return '판정 중';
      case 'EVALUATED':
        if (e.rank === null) {
          return '낙첨';
        }
        return e.rank + '등' + (e.prizePerGame ? ' (' + Number(e.prizePerGame).toLocaleString('ko-KR') + '원)' : ' (금액 확인 중)');
      default: return '';
    }
  }

  async function load(reset) {
    listError.classList.add('hidden');
    if (reset) {
      generation += 1;
      cursor = null;
      Ui.clear(list);
    }
    const mine = generation;
    more.disabled = true;
    const params = new URLSearchParams();
    if (query.round) {
      params.set('round', query.round);
    }
    if (query.purchased !== undefined) {
      params.set('purchased', query.purchased);
    }
    if (cursor) {
      params.set('cursor', cursor);
    }
    let page;
    try {
      page = (await Api.request('GET', '/me/lotto/records' + (params.toString() ? '?' + params : ''))).data;
    } catch (e) {
      if (mine === generation) {
        Ui.showError(listError, e);
        more.disabled = false;
        if (reset) {
          more.classList.add('hidden');
        }
      }
      return;
    }
    if (mine !== generation) {
      return;
    }
    more.disabled = false;
    if (page.emptyReason === 'NO_CURRENT_RECORDS') {
      window.location.assign('/lotto.html');
      return;
    }
    info.textContent = page.selectedRound ? page.selectedRound + '회 기록' : '';
    if (page.emptyReason === 'NO_MATCH') {
      info.textContent += ' · 조건에 맞는 기록이 없습니다.';
    } else if (page.emptyReason === 'NO_RECORDS') {
      info.textContent += ' · 이 회차의 기록이 없습니다.';
    }
    page.items.forEach((record) => list.appendChild(row(record)));
    cursor = page.nextCursor;
    more.classList.toggle('hidden', !cursor);
  }

  function row(record) {
    const item = Ui.el('li');
    item.appendChild(Ui.balls(record.numbers));
    const meta = Ui.el('div', null, 'row');
    const origin = [];
    if (record.recommended) {
      origin.push('추천');
    }
    if (record.purchased) {
      origin.push('구매');
    }
    meta.appendChild(Ui.el('span', origin.join('·'), 'muted'));
    meta.appendChild(Ui.el('span', evaluationText(record.evaluation)));
    if (record.purchased) {
      const cancel = Ui.el('button', '구매 취소', 'secondary');
      cancel.type = 'button';
      cancel.addEventListener('click', () => cancelPurchase(record, cancel));
      meta.appendChild(cancel);
    } else if (record.recommended) {
      const mark = Ui.el('button', '샀어요', 'secondary');
      mark.type = 'button';
      mark.addEventListener('click', () => register(record.round, [record.numbers], mark));
      meta.appendChild(mark);
    }
    item.appendChild(meta);
    return item;
  }

  function keyFor(name) {
    if (!pendingKeys.has(name)) {
      pendingKeys.set(name, Api.newKey());
    }
    return pendingKeys.get(name);
  }

  async function cancelPurchase(record, button) {
    const question = record.recommended
      ? '구매 표시를 풉니다. 추천받은 번호 기록은 남습니다. 계속할까요?'
      : '직접 등록한 번호를 지웁니다. 계속할까요?';
    if (!window.confirm(question)) {
      return;
    }
    button.disabled = true;
    const name = 'cancel:' + record.recordId + ':' + record.version;
    try {
      const token = await Api.commandToken('CANCEL_PURCHASE');
      await Api.command('POST', '/me/lotto/records/' + record.recordId + '/cancel-purchase', {
        token,
        key: keyFor(name),
        body: { expectedVersion: record.version }
      });
      pendingKeys.delete(name);
      await load(true);
    } catch (e) {
      if (!e.retryable) {
        pendingKeys.delete(name);
      }
      button.disabled = false;
      if (e.code === 'VERSION_CONFLICT') {
        await load(true);
      }
      Ui.showError(listError, e);
    }
  }

  async function register(round, sets, button) {
    const target = document.getElementById('register-result');
    target.classList.add('hidden');
    if (button) {
      button.disabled = true;
    }
    let name = null;
    try {
      let targetRound = round;
      if (!targetRound) {
        targetRound = (await Api.request('GET', '/lotto/context')).data.currentRound;
      }
      name = 'register:' + targetRound + ':' + JSON.stringify(sets);
      const token = await Api.commandToken('REGISTER_PURCHASE');
      const res = await Api.command('POST', '/me/lotto/purchases', {
        token,
        key: keyFor(name),
        body: {
          round: targetRound,
          entries: sets.map((numbers, i) => ({ clientItemId: 'item-' + i, numbers }))
        }
      });
      pendingKeys.delete(name);
      const outcome = res.data.data.items[0].outcome;
      Ui.clear(target);
      target.classList.remove('hidden');
      target.appendChild(Ui.el('div', outcome === 'ALREADY_REGISTERED' ? '이미 등록한 번호입니다.' : '등록했습니다.', 'notice'));
      if (res.data.data.lateRegistration) {
        target.appendChild(Ui.el('p', '판매 마감 뒤 등록이라 이번 회차 알림 대상이 아닙니다. 등수는 화면에서 확인할 수 있습니다.', 'muted'));
      }
      await load(true);
    } catch (e) {
      if (name && !e.retryable) {
        pendingKeys.delete(name);
      }
      Ui.showError(target, e);
    } finally {
      if (button) {
        button.disabled = false;
      }
    }
  }

  document.getElementById('filter').addEventListener('submit', (event) => {
    event.preventDefault();
    query = {};
    if (roundInput.value) {
      query.round = roundInput.value;
    }
    if (purchasedInput.value) {
      query.purchased = purchasedInput.value;
    }
    load(true);
  });

  document.getElementById('register').addEventListener('submit', (event) => {
    event.preventDefault();
    const numbers = document.getElementById('numbers').value
      .split(/[\s,]+/)
      .filter((v) => v !== '')
      .map((v) => Number(v));
    const target = document.getElementById('register-result');
    if (numbers.length !== 6 || numbers.some((n) => !Number.isInteger(n) || n < 1 || n > 45)
        || new Set(numbers).size !== 6) {
      Ui.showError(target, { message: '1~45 사이의 서로 다른 번호 6개를 넣어 주세요.' });
      return;
    }
    register(query.round ? Number(query.round) : null, [numbers], event.submitter || document.querySelector('#register button'));
  });

  more.addEventListener('click', () => load(false));
  await load(true);
});
