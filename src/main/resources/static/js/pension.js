'use strict';

// 연금복권 추천·내 기록·직접 등록(12 4·5절). 실패 뒤 다시 누르면 같은 키로 재전송한다.
document.addEventListener('DOMContentLoaded', async () => {
  const state = await Ui.header();
  const info = document.getElementById('round-info');
  const button = document.getElementById('recommend');
  const recommendError = document.getElementById('recommend-error');
  const list = document.getElementById('records');
  const pageInfo = document.getElementById('page-info');
  const listError = document.getElementById('list-error');
  const more = document.getElementById('more');
  const roundInput = document.getElementById('round');
  const purchasedInput = document.getElementById('purchased');
  const registerRound = document.getElementById('register-round');
  const registerResult = document.getElementById('register-result');
  const pendingKeys = new Map();
  let context = null;
  let cursor = null;
  let query = {};
  let generation = 0;

  const RESULT_STATE = {
    BEFORE_DRAW: '추첨 전',
    CHECKING: '결과 확인 중'
  };

  if (!state || state.kind !== 'MEMBER') {
    info.textContent = state
      ? '연금복권 추천과 기록은 로그인한 회원만 쓸 수 있습니다.'
      : '로그인 상태를 확인하지 못했습니다. 잠시 뒤 새로고침해 주세요.';
    document.getElementById('register').classList.add('hidden');
    document.getElementById('filter').classList.add('hidden');
    return;
  }

  function keyFor(name) {
    if (!pendingKeys.has(name)) {
      pendingKeys.set(name, Api.newKey());
    }
    return pendingKeys.get(name);
  }

  async function loadContext() {
    try {
      context = (await Api.request('GET', '/pension/context')).data;
    } catch (e) {
      Ui.showError(recommendError, e);
      info.textContent = '회차를 확인하지 못했습니다.';
      button.disabled = true;
      return;
    }
    if (context.recommendationOpen) {
      info.textContent = context.currentRound + '회 판매 중입니다. 마감 ' + Ui.time(context.salesCloseAt);
    } else {
      info.textContent = context.currentRound + '회 판매가 마감됐습니다. 다음 회차 판매가 시작되면 추천받을 수 있습니다.'
        + (context.nextOpenAt ? ' (' + Ui.time(context.nextOpenAt) + ' 시작)' : '');
    }
    if (!registerRound.value) {
      registerRound.value = context.currentRound;
    }
    button.disabled = !context.recommendationOpen;
  }

  async function recommend() {
    button.disabled = true;
    recommendError.classList.add('hidden');
    const mode = document.querySelector('input[name="mode"]:checked').value;
    const name = 'recommend:' + context.currentRound + ':' + mode;
    try {
      const token = await Api.commandToken('RECOMMEND_PENSION');
      const res = await Api.command('POST', '/pension/recommendations', {
        token,
        key: keyFor(name),
        body: { round: context.currentRound, mode }
      });
      pendingKeys.delete(name);
      const out = document.getElementById('tickets');
      Ui.clear(out);
      res.data.data.tickets.forEach((t) => {
        const li = Ui.el('li');
        li.appendChild(Ui.ticket(t.ticket));
        out.appendChild(li);
      });
      await load(true);
    } catch (e) {
      if (!e.retryable) {
        pendingKeys.delete(name);
      }
      Ui.showError(recommendError, e);
      if (e.code === 'ROUND_CHANGED') {
        await loadContext();
      }
    } finally {
      button.disabled = !(context && context.recommendationOpen);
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
      page = (await Api.request('GET', '/me/pension/records' + (params.toString() ? '?' + params : ''))).data;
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
    pageInfo.textContent = page.round + '회 기록';
    if (page.resultState && RESULT_STATE[page.resultState]) {
      pageInfo.textContent += ' · ' + RESULT_STATE[page.resultState];
    }
    if (reset && page.items.length === 0) {
      pageInfo.textContent += ' · 기록이 없습니다.';
    }
    page.items.forEach((record) => list.appendChild(row(record)));
    cursor = page.nextCursor;
    more.classList.toggle('hidden', !cursor);
  }

  function row(record) {
    const item = Ui.el('li');
    item.appendChild(Ui.ticket(record.ticket));
    const meta = Ui.el('div', null, 'row');
    const origin = [];
    if (record.recommended) {
      origin.push('추천');
    }
    if (record.purchased) {
      origin.push('구매');
    }
    meta.appendChild(Ui.el('span', origin.join('·'), 'muted'));
    if (record.rank) {
      meta.appendChild(Ui.el('span', Ui.pensionRank(record.rank)));
    }
    if (record.purchased) {
      const cancel = Ui.el('button', '구매 취소', 'secondary');
      cancel.type = 'button';
      cancel.addEventListener('click', () => cancelPurchase(record, cancel));
      meta.appendChild(cancel);
    } else if (record.recommended) {
      const mark = Ui.el('button', '샀어요', 'secondary');
      mark.type = 'button';
      mark.addEventListener('click', () => register(record.round, [record.ticket], mark));
      meta.appendChild(mark);
    }
    item.appendChild(meta);
    return item;
  }

  async function cancelPurchase(record, cancel) {
    const question = record.recommended
      ? '구매 표시를 풉니다. 추천받은 번호 기록은 남습니다. 계속할까요?'
      : '직접 등록한 번호를 지웁니다. 계속할까요?';
    if (!window.confirm(question)) {
      return;
    }
    cancel.disabled = true;
    const name = 'cancel:' + record.recordId + ':' + record.version;
    try {
      const token = await Api.commandToken('CANCEL_PENSION_PURCHASE');
      await Api.command('POST', '/me/pension/records/' + encodeURIComponent(record.recordId) + '/cancel-purchase', {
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
      cancel.disabled = false;
      if (e.code === 'VERSION_CONFLICT') {
        await load(true);
      }
      Ui.showError(listError, e);
    }
  }

  async function register(round, tickets, source) {
    registerResult.classList.add('hidden');
    if (source) {
      source.disabled = true;
    }
    const name = 'register:' + round + ':' + JSON.stringify(tickets);
    try {
      const token = await Api.commandToken('REGISTER_PENSION_PURCHASE');
      const res = await Api.command('POST', '/me/pension/purchases', {
        token,
        key: keyFor(name),
        body: {
          round,
          entries: tickets.map((ticket, i) => ({ clientItemId: 'item-' + i, ticket }))
        }
      });
      pendingKeys.delete(name);
      const items = res.data.data.items;
      const already = items.filter((i) => i.outcome === 'ALREADY_REGISTERED').length;
      Ui.clear(registerResult);
      registerResult.classList.remove('hidden');
      registerResult.appendChild(Ui.el('div',
        already === items.length ? '이미 등록한 번호입니다.' : (items.length - already) + '장을 등록했습니다.', 'notice'));
      await load(true);
    } catch (e) {
      if (!e.retryable) {
        pendingKeys.delete(name);
      }
      Ui.showError(registerResult, e);
    } finally {
      if (source) {
        source.disabled = false;
      }
    }
  }

  document.getElementById('register').addEventListener('submit', (event) => {
    event.preventDefault();
    const round = Number(registerRound.value);
    const digits = document.getElementById('digits').value.trim();
    const group = document.getElementById('group').value;
    if (!Number.isInteger(round) || round < 1 || !/^[0-9]{6}$/.test(digits)) {
      Ui.showError(registerResult, { message: '회차와 숫자 6자리를 넣어 주세요. 앞자리 0도 그대로 넣습니다.' });
      return;
    }
    const groups = group === 'ALL' ? [1, 2, 3, 4, 5] : [Number(group)];
    register(round, groups.map((g) => ({ group: g, digits })), event.submitter || document.querySelector('#register button'));
  });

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

  button.addEventListener('click', recommend);
  more.addEventListener('click', () => load(false));
  await loadContext();
  await load(true);
});
