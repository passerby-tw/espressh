'use strict';

const tabs = document.getElementById('tabs');
let nextTab = 1;
let current;

function addTab(autoConnect = false) {
  const panel = document.getElementById('panel').content.firstElementChild.cloneNode(true);
  const parts = [...panel.querySelectorAll('[id]')];
  for (const part of parts) part.dataset.part = part.id;
  const element = name => panel.querySelector('[data-part="' + name + '"]');
  const tab = document.createElement('button');
  tab.textContent = 'Terminal ' + nextTab++;
  tabs.append(tab);
  document.body.append(panel);

  function select(active) {
    panel.hidden = !active;
    tab.setAttribute('aria-pressed', String(active));
    for (const part of parts) {
      if (active) part.id = part.dataset.part;
      else part.removeAttribute('id');
    }
    if (!active) return;
    document.title = tab.title || 'Espressh Terminal';
    if (ready) {
      fit.fit();
      term.focus();
    } else element('code').focus();
  }

  tab.onclick = () => {
    if (current) current(false);
    current = select;
    select(true);
    tab.scrollIntoView({ block: 'nearest' });
  };

  function remove() {
    const other = tab.previousElementSibling || tab.nextElementSibling;
    tab.remove();
    panel.remove();
    term.dispose();
    if (current === select) {
      current = null;
      if (other) other.click();
      else addTab();
    }
  }

  const pair = element('pair');
  const statusEl = element('status');
  const closeBtn = element('closeBtn');
  const confirmEl = element('confirm');
  const container = element('term');
  const encoder = new TextEncoder();
  let ws;
  let pendingToken = 0;
  let ready = false;

  const term = new Terminal({
    convertEol: true,
    scrollback: 5000,
    fontSize: 14,
    theme: { background: '#111418', foreground: '#e6edf3' }
  });
  const fit = new FitAddon.FitAddon();
  term.loadAddon(fit);
  const observer = new ResizeObserver(() => { if (!panel.hidden) fit.fit(); });

  function send(message) {
    if (ready && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(message));
  }

  function sendBytes(bytes) {
    // Bound each message even for large clipboard pastes. VTS receives one byte stream.
    for (let i = 0; i < bytes.length; i += 8192) {
      const chunk = bytes.subarray(i, i + 8192);
      send({ type: 'input_b64', data: btoa(String.fromCharCode(...chunk)) });
    }
  }

  term.onData(data => {
    if (data === '\x03') send({ type: 'interrupt' });
    else sendBytes(encoder.encode(data));
  });
  term.onBinary(data => sendBytes(Uint8Array.from(data, c => c.charCodeAt(0))));
  term.onTitleChange(title => {
    tab.title = title;
    if (!panel.hidden) document.title = title || 'Espressh Terminal';
  });
  term.onResize(({ cols, rows }) => send({ type: 'resize', cols, rows }));
  term.attachCustomKeyEventHandler(event => {
    if (!event.ctrlKey) return true;
    const key = event.key.toLowerCase();
    if (event.shiftKey && (key === 'c' || key === 'v')) return false;
    if (key === 'w' || key === 'tab') {
      event.preventDefault();
      return false;
    }
    return true;
  });

  function decide(shutdown) {
    if (!pendingToken) return;
    send({ type: 'decide_close', token: pendingToken, shutdown });
    pendingToken = 0;
  }

  closeBtn.onclick = () => {
    closeBtn.disabled = true;
    send({ type: 'request_close' });
  };
  element('btnShutdown').onclick = () => decide(true);
  element('btnContinue').onclick = () => decide(false);
  confirmEl.onkeydown = event => {
    if (event.key.toLowerCase() === 's') decide(true);
    if (event.key.toLowerCase() === 'c') decide(false);
  };

  function receive({ data }) {
    const msg = JSON.parse(data);
    switch (msg.type) {
      case 'new_tab':
        addTab(Boolean(msg.auto));
        break;
      case 'ready':
        ready = true;
        statusEl.textContent = 'Connected (session #' + msg.sessionId + ')';
        closeBtn.hidden = false;
        observer.observe(container);
        fit.fit();
        if (!panel.hidden) term.focus();
        break;
      case 'output_b64':
        // xterm's byte decoder and ANSI parser persist across WebSocket messages.
        term.write(Uint8Array.from(atob(msg.data), c => c.charCodeAt(0)));
        break;
      case 'close_token':
        if (!msg.token) {
          ws.close();
        } else {
          pendingToken = msg.token;
          confirmEl.hidden = false;
          element('btnContinue').focus();
        }
        break;
      case 'decide_ack':
        confirmEl.hidden = true;
        closeBtn.disabled = false;
        if (!panel.hidden) term.focus();
        break;
      case 'closed':
        ws.close();
        break;
      case 'error':
        statusEl.textContent = msg.message;
        break;
    }
  }

  async function connectTerminal() {
    const ticketResponse = await fetch('/api/ws-ticket', { method: 'POST' });
    if (!ticketResponse.ok) throw new Error('Could not obtain a terminal ticket.');
    const { ticket } = await ticketResponse.json();
    ws = new WebSocket('ws://' + location.host + '/ws');
    pair.hidden = true;
    container.hidden = false;
    statusEl.textContent = 'Connecting…';
    term.open(container);
    if (!panel.hidden) fit.fit();
    ws.onopen = () => {
      ws.send(JSON.stringify({ type: 'auth', ticket, cols: term.cols, rows: term.rows }));
    };
    ws.onmessage = receive;
    ws.onclose = () => {
      ready = false;
      observer.disconnect();
      term.options.disableStdin = true;
      confirmEl.hidden = closeBtn.hidden = true;
      statusEl.textContent = 'Disconnected';
      if (tabs.childElementCount > 1) remove();
      else {
        tab.textContent += ' ×';
        tab.onclick = remove;
      }
    };
  }

  pair.onsubmit = async event => {
    event.preventDefault();
    const button = element('pairBtn');
    if (button.disabled) return;
    button.disabled = true;
    element('pairErr').textContent = '';
    try {
      const response = await fetch('/api/pair', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ code: element('code').value.trim() })
      });
      if (!response.ok) throw new Error('Invalid or expired pairing code.');
      element('code').value = '';
      await connectTerminal();
    } catch (error) {
      element('pairErr').textContent = error.message;
      button.disabled = false;
    }
  };

  tab.click();
  if (autoConnect) {
    pair.hidden = true;
    statusEl.textContent = 'Connecting…';
    connectTerminal().catch(() => {
      pair.hidden = false;
      statusEl.textContent = 'Pairing required';
      if (!panel.hidden) element('code').focus();
    });
  }
}

addTab();
