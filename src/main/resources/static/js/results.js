'use strict';

document.addEventListener('DOMContentLoaded', async () => {
  await Ui.header();
  const roundInput = document.getElementById('round');
  const resultBox = document.getElementById('result');
  const resultError = document.getElementById('result-error');
  const rows = document.getElementById('check-rows');
  const MAX_SETS = 5;

  const STATE_TEXT = {
    NOT_PUBLISHED: '아직 발표되지 않았습니다.',
    DELAYED: '추첨은 끝났고 결과를 확인하는 중입니다.'
  };

  async function showResult(round) {
    resultError.classList.add('hidden');
    Ui.clear(resultBox);
    let result;
    try {
      result = (await Api.request('GET', '/lotto/rounds/' + encodeURIComponent(round) + '/result')).data;
    } catch (e) {
      Ui.showError(resultError, e);
      return;
    }
    resultBox.appendChild(Ui.el('h2', result.round + '회'));
    if (result.state !== 'PUBLISHED') {
      resultBox.appendChild(Ui.el('p', STATE_TEXT[result.state] || '', 'notice'));
      return;
    }
    resultBox.appendChild(Ui.balls(result.numbers, result.bonus));
    if (result.source === 'MANUAL' && !result.apiConfirmedAt) {
      resultBox.appendChild(Ui.el('p', '공식 결과 확인 전입니다.', 'muted'));
    }
    const table = Ui.el('table');
    const head = Ui.el('tr');
    ['등수', '1게임 당첨금'].forEach((h) => head.appendChild(Ui.el('th', h)));
    table.appendChild(head);
    result.prizes.forEach((prize) => {
      const tr = Ui.el('tr');
      tr.appendChild(Ui.el('td', prize.rank + '등'));
      tr.appendChild(Ui.el('td', prize.prizePerGame ? Number(prize.prizePerGame).toLocaleString('ko-KR') + '원' : '확인 중'));
      table.appendChild(tr);
    });
    resultBox.appendChild(table);
  }

  function addRow() {
    if (rows.children.length >= MAX_SETS) {
      return;
    }
    const row = Ui.el('div', null, 'row');
    const input = Ui.el('input');
    input.type = 'text';
    input.inputMode = 'numeric';
    input.placeholder = '예: 3 11 19 27 36 44';
    input.setAttribute('aria-label', '번호 6개');
    row.appendChild(input);
    rows.appendChild(row);
  }

  async function check(event) {
    event.preventDefault();
    const error = document.getElementById('check-error');
    const out = document.getElementById('check-result');
    error.classList.add('hidden');
    Ui.clear(out);
    const sets = [];
    for (const input of rows.querySelectorAll('input')) {
      if (!input.value.trim()) {
        continue;
      }
      const numbers = input.value.split(/[\s,]+/).filter((v) => v !== '').map(Number);
      if (numbers.length !== 6 || numbers.some((n) => !Number.isInteger(n) || n < 1 || n > 45)
          || new Set(numbers).size !== 6) {
        Ui.showError(error, { message: '1~45 사이의 서로 다른 번호 6개씩 넣어 주세요.' });
        return;
      }
      sets.push(numbers);
    }
    if (sets.length === 0 || !roundInput.value) {
      Ui.showError(error, { message: '회차와 번호를 넣어 주세요.' });
      return;
    }
    try {
      const res = await Api.request('POST', '/lotto/check', { body: { round: Number(roundInput.value), sets } });
      res.data.items.forEach((item) => {
        const li = Ui.el('li');
        li.appendChild(Ui.balls(item.numbers));
        const e = item.evaluation;
        let text = STATE_TEXT[e.state] || '판정 중';
        if (e.state === 'EVALUATED') {
          text = e.rank === null ? '낙첨' : e.rank + '등';
        }
        li.appendChild(Ui.el('span', text));
        out.appendChild(li);
      });
    } catch (e) {
      Ui.showError(error, e);
    }
  }

  document.getElementById('round-form').addEventListener('submit', (event) => {
    event.preventDefault();
    showResult(roundInput.value);
  });
  document.getElementById('add-row').addEventListener('click', addRow);
  document.getElementById('check-form').addEventListener('submit', check);
  addRow();

  try {
    const context = (await Api.request('GET', '/lotto/context')).data;
    const round = context.recommendationOpen ? context.currentRound - 1 : context.currentRound;
    if (round >= 1) {
      roundInput.value = round;
      await showResult(round);
    }
  } catch (e) {
    Ui.showError(resultError, e);
  }
});
