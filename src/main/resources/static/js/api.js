// 공통 API 도우미(D-066). 화면에 넣는 값은 모두 textContent로 넣는다(03 6.4).
'use strict';

const Api = (() => {
  let session = null;

  /**
   * API를 부른다. 변경 요청은 메모리의 CSRF 토큰을 붙인다. 토큰이 없으면 먼저 세션을 다시 읽고,
   * 403 CSRF_REJECTED면 토큰을 다시 받아 한 번만 다시 보낸다(D-051).
   */
  async function request(method, path, options = {}) {
    if (method !== 'GET' && !(session && session.csrfToken)) {
      await reloadSession();
    }
    try {
      return await send(method, path, options);
    } catch (e) {
      if (method !== 'GET' && e.code === 'CSRF_REJECTED' && !options.csrfRetried) {
        await reloadSession();
        return send(method, path, { ...options, csrfRetried: true });
      }
      throw e;
    }
  }

  async function reloadSession() {
    try {
      await loadSession();
    } catch (e) {
      // 세션을 읽지 못하면 토큰 없이 보내고 서버의 오류를 그대로 보인다.
    }
  }

  async function send(method, path, { body, headers } = {}) {
    const init = { method, headers: { Accept: 'application/json', ...(headers || {}) }, credentials: 'same-origin' };
    if (method !== 'GET' && session && session.csrfToken) {
      init.headers['X-CSRF-TOKEN'] = session.csrfToken;
    }
    if (body !== undefined) {
      init.headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(body);
    }
    let response;
    try {
      response = await fetch('/api/v1' + path, init);
    } catch (e) {
      throw { status: 0, code: 'NETWORK', message: '서버에 연결하지 못했습니다. 잠시 뒤 다시 시도해 주세요.', retryable: true };
    }
    const text = await response.text();
    let data = null;
    if (text) {
      try {
        data = JSON.parse(text);
      } catch (e) {
        data = null;
      }
    }
    if (!response.ok) {
      throw {
        status: response.status,
        code: data && data.code ? data.code : 'HTTP_' + response.status,
        message: data && data.message ? data.message : '요청을 처리하지 못했습니다.',
        retryable: Boolean(data && data.retryable),
        details: data ? data.details : null
      };
    }
    return { status: response.status, data };
  }

  /** 세션 상태를 읽어 CSRF 토큰을 메모리에 둔다. */
  async function loadSession() {
    session = (await send('GET', '/session')).data;
    return session;
  }

  /** 관리자 인증처럼 응답이 새 CSRF 토큰을 줄 때 메모리의 토큰을 바꾼다. */
  function setCsrfToken(token) {
    session = { ...(session || {}), csrfToken: token };
  }

  /** 명령 토큰을 받는다. */
  async function commandToken(operation, extra = {}) {
    const res = await request('POST', '/command-tokens', { body: { operation, ...extra } });
    return res.data.token;
  }

  /** 명령 요청. 같은 요청을 다시 보낼 때는 같은 key를 넘긴다. */
  async function command(method, path, { token, key, body }) {
    return request(method, path, {
      body,
      headers: { 'X-Command-Token': token, 'Idempotency-Key': key }
    });
  }

  function newKey() {
    return crypto.randomUUID();
  }

  return { request, loadSession, setCsrfToken, commandToken, command, newKey, get session() { return session; } };
})();

const Ui = (() => {
  function el(tag, text, className) {
    const node = document.createElement(tag);
    if (text !== undefined && text !== null) {
      node.textContent = String(text);
    }
    if (className) {
      node.className = className;
    }
    return node;
  }

  function clear(node) {
    while (node.firstChild) {
      node.removeChild(node.firstChild);
    }
  }

  function showError(target, error) {
    clear(target);
    target.classList.remove('hidden');
    target.appendChild(el('div', error && error.message ? error.message : '오류가 났습니다.', 'error'));
  }

  function balls(numbers, bonus) {
    const box = el('div', null, 'balls');
    numbers.forEach((n) => box.appendChild(el('span', n, 'ball')));
    if (bonus !== undefined && bonus !== null) {
      box.appendChild(el('span', '+', 'muted'));
      box.appendChild(el('span', bonus, 'ball bonus'));
    }
    return box;
  }

  function time(iso) {
    if (!iso) {
      return '';
    }
    return new Date(iso).toLocaleString('ko-KR', { timeZone: 'Asia/Seoul' });
  }

  /** 상단 메뉴의 로그인 상태를 채운다. */
  async function header() {
    const slot = document.getElementById('account');
    if (!slot) {
      return null;
    }
    clear(slot);
    let state;
    try {
      state = await Api.loadSession();
    } catch (e) {
      slot.appendChild(el('span', '상태를 확인하지 못했습니다', 'muted'));
      return null;
    }
    if (state.kind === 'MEMBER') {
      const out = el('button', '로그아웃', 'secondary');
      out.type = 'button';
      out.addEventListener('click', async () => {
        const logout = () => fetch('/logout', {
          method: 'POST',
          headers: { 'X-CSRF-TOKEN': Api.session ? Api.session.csrfToken : '' },
          credentials: 'same-origin'
        });
        out.disabled = true;
        let res = await logout().catch(() => null);
        if (res && res.status === 403) {
          res = await Api.loadSession().then(logout).catch(() => null);
        }
        if (res && res.ok) {
          window.location.assign('/');
          return;
        }
        out.disabled = false;
        slot.appendChild(el('span', '로그아웃하지 못했습니다. 다시 눌러 주세요', 'muted'));
      });
      slot.appendChild(out);
    } else {
      const login = el('a', '구글로 로그인', 'button');
      login.href = '/oauth2/authorization/google';
      slot.appendChild(login);
    }
    return state;
  }

  /** 연금복권 한 장(조와 6자리). 6자리는 문자열 그대로 보인다. */
  function ticket(t) {
    const box = el('div', null, 'balls');
    box.appendChild(el('span', t.group + '조', 'ball group'));
    for (const d of t.digits) {
      box.appendChild(el('span', d, 'ball digit'));
    }
    return box;
  }

  const PENSION_RANK = {
    FIRST: '1등', SECOND: '2등', BONUS: '보너스', THIRD: '3등', FOURTH: '4등',
    FIFTH: '5등', SIXTH: '6등', SEVENTH: '7등', NONE: '낙첨'
  };

  function pensionRank(rank) {
    return PENSION_RANK[rank] || '';
  }

  return { el, clear, showError, balls, ticket, pensionRank, time, header };
})();
