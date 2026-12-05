'use strict';

document.addEventListener('DOMContentLoaded', async () => {
  const state = await Ui.header();
  const info = document.getElementById('round-info');
  const button = document.getElementById('recommend');
  const error = document.getElementById('recommend-error');
  let context = null;
  let pending = null;

  function signedIn() {
    return Boolean(state) && (state.kind === 'MEMBER' || state.kind === 'GUEST');
  }

  async function loadContext() {
    try {
      context = (await Api.request('GET', '/lotto/context')).data;
    } catch (e) {
      Ui.showError(error, e);
      info.textContent = '회차를 확인하지 못했습니다.';
      return;
    }
    if (context.recommendationOpen) {
      info.textContent = context.currentRound + '회 판매 중입니다.';
    } else {
      info.textContent = context.currentRound + '회 판매가 마감됐습니다. 다음 회차 판매가 시작되면 추천받을 수 있습니다.'
        + (context.nextOpenAt ? ' (' + Ui.time(context.nextOpenAt) + ' 시작)' : '');
    }
    button.disabled = !(context.recommendationOpen && signedIn());
  }

  async function recommend() {
    button.disabled = true;
    error.classList.add('hidden');
    try {
      if (!pending || pending.round !== context.currentRound) {
        pending = {
          round: context.currentRound,
          key: Api.newKey(),
          token: await Api.commandToken('RECOMMEND', {
            round: context.currentRound,
            scheduleVersion: context.scheduleVersion
          })
        };
      }
      const res = await Api.command('POST', '/lotto/recommendations', {
        token: pending.token,
        key: pending.key,
        body: { round: pending.round, scheduleVersion: context.scheduleVersion, include: [], exclude: [] }
      });
      pending = null;
      show(res.data.data);
    } catch (e) {
      if (!e.retryable) {
        pending = null;
      }
      Ui.showError(error, e);
      if (e.code === 'ROUND_CHANGED') {
        await loadContext();
      }
    } finally {
      button.disabled = !(context && context.recommendationOpen && signedIn());
    }
  }

  function show(data) {
    const list = document.getElementById('sets');
    Ui.clear(list);
    data.sets.forEach((set, i) => {
      const item = Ui.el('li');
      item.appendChild(Ui.el('span', String.fromCharCode(65 + i) + ' ', 'muted'));
      item.appendChild(Ui.balls(set.numbers));
      list.appendChild(item);
    });
    document.getElementById('result').classList.remove('hidden');
  }

  button.addEventListener('click', recommend);
  if (state && state.kind === 'NONE') {
    info.textContent = '추천을 받으려면 먼저 로그인하세요.';
  }
  await loadContext();
});
