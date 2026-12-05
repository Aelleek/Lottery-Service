'use strict';

// 연금복권 회차 결과와 저장 없는 즉시 확인(12 6.3절). 조회 실패를 낙첨이나 빈 결과로 바꾸지 않는다.
document.addEventListener('DOMContentLoaded', async () => {
  await Ui.header();
  const roundInput = document.getElementById('round');
  const resultBox = document.getElementById('result');
  const resultError = document.getElementById('result-error');
  const rows = document.getElementById('check-rows');
  const MAX_TICKETS = 20;

  const STATE_TEXT = {
    BEFORE_DRAW: '추첨 전입니다.',
    CHECKING: '추첨은 끝났고 결과를 확인하는 중입니다.'
  };

  const CHECK_TEXT = {
    BEFORE_DRAW: '발표 전',
    CHECKING: '결과 확인 중'
  };

  async function showResult(round) {
    resultError.classList.add('hidden');
    Ui.clear(resultBox);
    let result;
    try {
      result = (await Api.request('GET', '/pension/rounds/' + encodeURIComponent(round) + '/result')).data;
    } catch (e) {
      Ui.showError(resultError, e);
      return;
    }
    resultBox.appendChild(Ui.el('h2', result.round + '회'));
    resultBox.appendChild(Ui.el('p', '추첨 ' + Ui.time(result.drawAt), 'muted'));
    if (result.state !== 'PUBLISHED') {
      resultBox.appendChild(Ui.el('p', STATE_TEXT[result.state] || '', 'notice'));
    } else {
      resultBox.appendChild(Ui.el('p', '1등'));
      resultBox.appendChild(Ui.ticket(result.first));
      resultBox.appendChild(Ui.el('p', '보너스(각 조)'));
      const bonus = Ui.el('div', null, 'balls');
      for (const d of result.bonusDigits) {
        bonus.appendChild(Ui.el('span', d, 'ball digit bonus'));
      }
      resultBox.appendChild(bonus);
      if (result.source === 'MANUAL' && !result.apiConfirmedAt) {
        resultBox.appendChild(Ui.el('p', '공식 결과 확인 전입니다.', 'muted'));
      }
    }
    const table = Ui.el('table');
    const head = Ui.el('tr');
    ['등수', '1장 당첨금(세전)'].forEach((h) => head.appendChild(Ui.el('th', h)));
    table.appendChild(head);
    result.prizes.forEach((prize) => {
      const tr = Ui.el('tr');
      tr.appendChild(Ui.el('td', prize.label));
      tr.appendChild(Ui.el('td', prize.prize));
      table.appendChild(tr);
    });
    resultBox.appendChild(table);
  }

  function addRow() {
    if (rows.children.length >= MAX_TICKETS) {
      return;
    }
    const row = Ui.el('div', null, 'row');
    const group = Ui.el('select');
    group.setAttribute('aria-label', '조');
    [1, 2, 3, 4, 5].forEach((g) => {
      const option = Ui.el('option', g + '조');
      option.value = String(g);
      group.appendChild(option);
    });
    const digits = Ui.el('input');
    digits.type = 'text';
    digits.inputMode = 'numeric';
    digits.maxLength = 6;
    digits.placeholder = '예: 012345';
    digits.setAttribute('aria-label', '6자리');
    row.appendChild(group);
    row.appendChild(digits);
    rows.appendChild(row);
  }

  async function check(event) {
    event.preventDefault();
    const error = document.getElementById('check-error');
    const out = document.getElementById('check-result');
    error.classList.add('hidden');
    Ui.clear(out);
    const tickets = [];
    for (const row of rows.children) {
      const digits = row.querySelector('input').value.trim();
      if (!digits) {
        continue;
      }
      if (!/^[0-9]{6}$/.test(digits)) {
        Ui.showError(error, { message: '숫자 6자리씩 넣어 주세요. 앞자리 0도 그대로 넣습니다.' });
        return;
      }
      tickets.push({ group: Number(row.querySelector('select').value), digits });
    }
    if (tickets.length === 0 || !roundInput.value) {
      Ui.showError(error, { message: '회차와 번호를 넣어 주세요.' });
      return;
    }
    try {
      const res = await Api.request('POST', '/pension/check', { body: { round: Number(roundInput.value), tickets } });
      res.data.items.forEach((item) => {
        const li = Ui.el('li');
        li.appendChild(Ui.ticket(item.ticket));
        li.appendChild(Ui.el('span', res.data.state === 'PUBLISHED' ? Ui.pensionRank(item.rank) : CHECK_TEXT[res.data.state] || ''));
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
    const context = (await Api.request('GET', '/pension/context')).data;
    const round = context.recommendationOpen ? context.currentRound - 1 : context.currentRound;
    if (round >= 1) {
      roundInput.value = round;
      await showResult(round);
    }
  } catch (e) {
    Ui.showError(resultError, e);
  }
});
