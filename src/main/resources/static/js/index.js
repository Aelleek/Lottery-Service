'use strict';

document.addEventListener('DOMContentLoaded', async () => {
  const state = await Ui.header();
  const box = document.getElementById('login-state');
  const params = new URLSearchParams(window.location.search);
  if (params.get('login') === 'failed') {
    Ui.showError(document.getElementById('login-error'), { message: '로그인하지 못했습니다. 다시 시도해 주세요.' });
  } else if (params.get('reauth') === 'failed') {
    Ui.showError(document.getElementById('login-error'), {
      message: '다시 로그인하지 못했습니다. 관리자 화면으로 돌아가 "다시 로그인"을 한 번 더 눌러 주세요.'
    });
  }
  if (!state) {
    return;
  }
  box.classList.remove('hidden');
  box.textContent = state.kind === 'MEMBER'
    ? '로그인되어 있습니다. 위 메뉴에서 시작하세요.'
    : '로그인하면 추천받은 번호와 산 번호를 기록할 수 있습니다.';
});
