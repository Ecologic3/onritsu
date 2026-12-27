// Tabs of test.html. Opens on the system of the visitor, on Android if there is no tab for it.
(() => {
  const tabs = [...document.querySelectorAll('.term-tab')];
  const panels = document.querySelectorAll('.term-panel');

  const show = (name) => {
    tabs.forEach((tab) => {
      const isActive = tab.dataset.tab === name;
      tab.classList.toggle('active', isActive);
      tab.setAttribute('aria-pressed', String(isActive));
    });
    panels.forEach((panel) => panel.classList.toggle('active', panel.dataset.panel === name));
  };

  tabs.forEach((tab) => tab.addEventListener('click', () => show(tab.dataset.tab)));

  const agent = navigator.userAgent;
  if (/Windows/.test(agent)) show('windows');
  else if (/Linux/.test(agent) && !/Android/.test(agent)) show('linux');
})();
