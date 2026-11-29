// Scan2Com · llamadas de voz por la app (WebRTC). Lo usan la app (/app/) y la web de escaneo (scan.html).
// La voz va directa entre los dos aparatos. El servidor solo guarda la llamada (tabla calls) y avisa al otro lado.
// Señalización: canal de Supabase Realtime "call:<id>" (mensajes ready / offer / answer / ice / bye).
//
//   S2CCall.open({ sb, rpc, id, role: 'caller' | 'callee', name, token, answer, onEnd })
//     sb    cliente de Supabase (para el canal)
//     rpc   (fn, args) => Promise<data>  (cada página llama a sus funciones a su manera)
//     token token del chat de quien escaneó (web sin cuenta); null en la app
//     answer true: contestar sin preguntar (se pulsó "Contestar" en la notificación de Android)
(() => {
  const ICE = [{ urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'] }];
  const RING_MS = 45000;
  let cur = null;
  const css = `
.s2cc{position:fixed;inset:0;z-index:2000;background:linear-gradient(180deg,#10302a,#0b1b18 60%,#050b0a);color:#fff;display:flex;flex-direction:column;align-items:center;font-family:system-ui,-apple-system,Roboto,sans-serif;padding:calc(env(safe-area-inset-top) + 56px) 20px calc(env(safe-area-inset-bottom) + 40px)}
.s2cc .av{width:116px;height:116px;border-radius:50%;background:#1f5c4f;display:flex;align-items:center;justify-content:center;font-size:52px;font-weight:600;box-shadow:0 0 0 0 rgba(47,194,58,.5)}
.s2cc.s2ring .av{animation:s2ccp 1.6s infinite}
@keyframes s2ccp{0%{box-shadow:0 0 0 0 rgba(47,194,58,.55)}100%{box-shadow:0 0 0 34px rgba(47,194,58,0)}}
.s2cc .nm{font-size:28px;font-weight:600;margin-top:26px;text-align:center;max-width:100%;overflow:hidden;text-overflow:ellipsis}
.s2cc .st{font-size:16px;opacity:.75;margin-top:8px;min-height:22px;font-variant-numeric:tabular-nums}
.s2cc .br{font-size:13px;opacity:.5;margin-top:4px}
.s2cc .bt{margin-top:auto;display:flex;gap:44px;justify-content:center;align-items:flex-end}
.s2cc .b{display:flex;flex-direction:column;align-items:center;gap:8px;font-size:13px;opacity:.95;background:none;border:0;color:#fff;padding:0}
.s2cc .b i{width:72px;height:72px;border-radius:50%;display:flex;align-items:center;justify-content:center;background:rgba(255,255,255,.14)}
.s2cc .b.red i{background:#e53935}.s2cc .b.green i{background:#2fc23a}.s2cc .b.on i{background:#fff;color:#10302a}
.s2cc .b.green i{animation:s2ccb 1.2s infinite}@keyframes s2ccb{50%{transform:translateY(-6px)}}
.s2cc svg{width:32px;height:32px}`;
  const SV = p => `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">${p}</svg>`;
  const PH = '<path d="M22 16.9v3a2 2 0 0 1-2.2 2 19.8 19.8 0 0 1-8.6-3.1 19.5 19.5 0 0 1-6-6A19.8 19.8 0 0 1 2.1 4.2 2 2 0 0 1 4.1 2h3a2 2 0 0 1 2 1.7c.1.9.4 1.8.7 2.7a2 2 0 0 1-.5 2.1L8.1 9.8a16 16 0 0 0 6 6l1.3-1.3a2 2 0 0 1 2.1-.4c.9.3 1.8.6 2.7.7a2 2 0 0 1 1.8 2z"/>';
  const IC = {
    up: SV(PH.replace('<path', '<path fill="currentColor" stroke="none"')),
    down: `<svg viewBox="0 0 24 24" style="transform:rotate(135deg)"><path fill="currentColor" d="${PH.match(/d="([^"]+)"/)[1]}"/></svg>`,
    mic: SV('<rect x="9" y="2" width="6" height="12" rx="3"/><path d="M5 10a7 7 0 0 0 14 0M12 19v3"/>'),
    spk: SV('<path d="M11 5 6 9H2v6h4l5 4V5z"/><path d="M15.5 8.5a5 5 0 0 1 0 7M19 5a10 10 0 0 1 0 14"/>'),
    micOff: SV('<path d="M2 2l20 20M9 9v1a3 3 0 0 0 5.1 2.1M15 9.3V5a3 3 0 0 0-5.9-.6M17 16.9A7 7 0 0 1 5 10M19 10a7 7 0 0 1-.1 1.2M12 19v3"/>'),
    spk: SV('<path d="M11 5 6 9H2v6h4l5 4z" fill="currentColor"/><path d="M15.5 8.5a5 5 0 0 1 0 7M19 5a10 10 0 0 1 0 14"/>'),
  };
  // tonos: llamada saliente (425 Hz, como en España) y entrante (dos tonos)
  let ac = null, toneT = null;
  function tone(kind) {
    stopTone();
    try { ac = ac || new (window.AudioContext || window.webkitAudioContext)(); ac.resume?.(); } catch (e) { return; }
    const beep = (f, ms) => { const o = ac.createOscillator(), g = ac.createGain(); o.frequency.value = f; g.gain.value = 0; o.connect(g).connect(ac.destination); const t = ac.currentTime; g.gain.linearRampToValueAtTime(0.18, t + 0.03); g.gain.setValueAtTime(0.18, t + ms / 1000 - 0.05); g.gain.linearRampToValueAtTime(0, t + ms / 1000); o.start(t); o.stop(t + ms / 1000 + 0.05); };
    const play = kind === 'back' ? () => beep(425, 1500) : () => { beep(880, 400); setTimeout(() => beep(660, 400), 450); setTimeout(() => { beep(880, 400); setTimeout(() => beep(660, 400), 450); }, 1000); };
    play(); toneT = setInterval(play, kind === 'back' ? 4500 : 3500);
    if (kind === 'in' && navigator.vibrate) navigator.vibrate([600, 400, 600, 400, 600]);
  }
  function stopTone() { clearInterval(toneT); toneT = null; if (navigator.vibrate) navigator.vibrate(0); }
  const nativeStop = done => { try { const A = window.Capacitor?.Plugins?.ScanAuto; done ? A?.callDone?.() : A?.callStop?.(); } catch (e) {} };
  const mmss = s => Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0');

  function open(o) {
    if (cur && cur.id === o.id) return cur;
    if (cur) cur.end('ended', true);
    if (!document.getElementById('s2ccss')) { const st = document.createElement('style'); st.id = 's2ccss'; st.textContent = css; document.head.appendChild(st); }
    const el = document.createElement('div'); el.className = 's2cc s2ring';
    const ini = (o.name || '?').trim().charAt(0).toUpperCase() || '?';
    el.innerHTML = `<div class="av">${ini}</div><div class="nm"></div><div class="st"></div><div class="br">${window.S2C_T ? window.S2C_T('Llamada de Scan2Com · sin números de teléfono') : 'Llamada de Scan2Com · sin números de teléfono'}</div><div class="bt"></div><audio autoplay playsinline></audio>`;
    el.querySelector('.nm').textContent = o.name || 'Scan2Com';
    document.body.appendChild(el);
    const $st = el.querySelector('.st'), $bt = el.querySelector('.bt'), au = el.querySelector('audio');
    const c = cur = { id: o.id, el, state: 'ringing', muted: false };
    let pc = null, mic = null, ch = null, t0 = 0, tick = null, ringT = null, readyT = null, gotOffer = false, iceQ = [], done = false;
    const status = t => { $st.textContent = window.S2C_T ? window.S2C_T(t) : t; };   // en la web del escaneo, en el idioma de quien escanea
    const send = (event, payload = {}) => ch?.send({ type: 'broadcast', event, payload });
    const buttons = list => { $bt.innerHTML = list.map(b => `<button class="b ${b.c || ''}" data-k="${b.k}"><i>${b.i}</i>${window.S2C_T ? window.S2C_T(b.t) : b.t}</button>`).join(''); list.forEach(b => { $bt.querySelector(`[data-k="${b.k}"]`).onclick = b.f; }); };
    const inCall = () => { c.spk = false; if (!c.webRoute) spk(false); inCallB(); };
    const inCallB = () => buttons([
      { k: 'mute', t: 'Silenciar', i: IC.mic, f: () => { c.muted = !c.muted; mic?.getAudioTracks().forEach(t => t.enabled = !c.muted); const b = $bt.querySelector('[data-k="mute"]'); b.classList.toggle('on', c.muted); b.querySelector('i').innerHTML = c.muted ? IC.micOff : IC.mic; } },
      ...(window.Capacitor?.Plugins?.ScanAuto?.callAudio ? [{ k: 'spk', t: 'Altavoz', i: IC.spk, f: () => { c.spk = !c.spk; route(c.spk); $bt.querySelector('[data-k="spk"]').classList.toggle('on', c.spk); } }] : []),
      { k: 'end', t: 'Colgar', c: 'red', i: IC.down, f: () => end('ended') },
    ]);
    // como una llamada normal: por el auricular; el botón Altavoz lo cambia (solo en la app de Android)
    // si el móvil no obedece (se queda en altavoz o en auricular), se enseña un dato técnico pequeño para poder arreglarlo
    const spk = on => { try { const p = window.Capacitor?.Plugins?.ScanAuto?.callAudio?.({ speaker: !!on }); p?.then?.(r => { if (!r || !('ok' in r) || done) return; let d = el.querySelector('.audi'); if (!d) { d = document.createElement('div'); d.className = 'audi'; d.style.cssText = 'font-size:10px;opacity:.55;margin-top:6px;text-align:center;padding:0 12px;word-break:break-all'; $st.after(d); } d.textContent = r.ok ? '' : 'Audio: ' + r.info; if (!r.ok) window.errLog?.('llamada', 'El audio no cambia a ' + (on ? 'altavoz' : 'auricular'), r.info); }, () => {}); } catch (e) {} };
    const spkKeep = () => [0, 400, 1200, 2500].forEach(ms => setTimeout(() => { if (!done && !c.webRoute) spk(!!c.spk); }, ms));
    const AUD = { echoCancellation: true, noiseSuppression: true, autoGainControl: true };
    const routeDev = async sp => { try { return (await navigator.mediaDevices.enumerateDevices()).find(d => d.kind === 'audioinput' && (sp ? /speakerphone/i : /earpiece/i).test(d.label)) || null; } catch (e) { return null; } };
    const micOn = async d => { try { mic?.getTracks().forEach(t => t.stop()); } catch (e) {}
      try { return await navigator.mediaDevices.getUserMedia({ audio: { ...AUD, deviceId: { exact: d.deviceId } } }); } catch (e) { try { mic = await navigator.mediaDevices.getUserMedia({ audio: AUD }); } catch (e2) {} return null; } };
    // cambiar entre auricular y altavoz durante la llamada
    async function route(sp) {
      if (!c.webRoute) return spk(sp);
      const d = await routeDev(sp); if (!d) return spk(sp);
      const s2 = await micOn(d); if (s2) mic = s2; const t = mic?.getAudioTracks()[0]; if (!t) return; t.enabled = !c.muted;
      try { const sd = pc?.getSenders().find(x => !x.track || x.track.kind === 'audio'); if (sd) await sd.replaceTrack(t); } catch (e) {}
    }
    async function getMic() {
      try { mic = await navigator.mediaDevices.getUserMedia({ audio: AUD });
        // auricular por defecto: se elige el micrófono «Headset earpiece» del navegador, que es quien decide por dónde suena la llamada
        // (en algunos móviles, p. ej. Xiaomi con Android 12, cambiarlo desde fuera no hace efecto: siempre sonaba por el altavoz)
        const d = await routeDev(false); if (d) { const s2 = await micOn(d); if (s2) { mic = s2; c.webRoute = true; } }
        return true; }
      catch (e) { window.errLog?.('llamada', 'Sin micrófono: ' + (e?.name || ''), e?.message); status('Sin permiso de micrófono'); setTimeout(() => end(o.role === 'caller' ? 'ended' : 'declined'), 1800); return false; }
    }
    function makePc() {
      pc = new RTCPeerConnection({ iceServers: ICE });
      mic.getTracks().forEach(t => pc.addTrack(t, mic));
      pc.ontrack = e => { au.srcObject = e.streams[0]; au.play?.().catch(() => {}); spkKeep(); };   // al empezar a sonar el otro, algunos móviles pasan solos al altavoz: se vuelve a poner lo elegido
      pc.onicecandidate = e => { if (e.candidate) send('ice', { c: e.candidate.toJSON() }); };
      pc.onconnectionstatechange = () => {
        if (pc.connectionState === 'connected' && !t0) { stopTone(); el.classList.remove('s2ring'); t0 = Date.now(); tick = setInterval(() => status(mmss(Math.round((Date.now() - t0) / 1000))), 1000); status('0:00'); }
        if (pc.connectionState === 'connected') { spkKeep(); clearTimeout(c.rT); c.tries = 0; if (t0) status(mmss(Math.round((Date.now() - t0) / 1000))); }
        // se corta la red un momento (cambio de wifi a datos, cobertura…): quien llamó renegocia la conexión en vez de dejar la llamada muda
        if (pc.connectionState === 'disconnected' || (pc.connectionState === 'failed' && t0)) { clearTimeout(c.rT); c.rT = setTimeout(restart, pc.connectionState === 'failed' ? 0 : 2500); }
        if (pc.connectionState === 'failed' && !t0) { window.errLog?.('llamada', 'No conecta (sin camino directo entre los dos móviles)', o.role); status('No se ha podido conectar'); setTimeout(() => end('ended'), 1500); }
      };
    }
    async function restart() {
      if (done || !pc || pc.connectionState === 'connected') return;
      if ((c.tries = (c.tries || 0) + 1) > 4) { status('Se ha perdido la conexión'); return setTimeout(() => end('ended'), 1500); }
      window.errLog?.('llamada', 'Reconectando (se cortó la conexión)', o.role);
      status('Reconectando…');
      if (o.role === 'caller') { try { pc.restartIce?.(); await pc.setLocalDescription(await pc.createOffer({ iceRestart: true })); send('offer', { sdp: pc.localDescription.toJSON(), re: 1 }); } catch (e) {} }
      clearTimeout(c.rT); c.rT = setTimeout(restart, 6000);
    }
    const addIce = async cand => { try { await pc.addIceCandidate(cand); } catch (e) {} };
    async function onSignal(ev, p) {
      if (done) return;
      if (ev === 'bye') { status(p.r === 'declined' ? 'Llamada rechazada' : 'Llamada finalizada'); return end(null); }
      if (ev === 'ready' && o.role === 'caller' && !c.started) {
        c.started = true; clearTimeout(ringT); stopTone(); status('Conectando…');
        if (!await c.micP || done) return; makePc();
        await pc.setLocalDescription(await pc.createOffer()); send('offer', { sdp: pc.localDescription.toJSON() }); inCall();
      }
      if (ev === 'offer' && o.role === 'callee' && gotOffer && pc && p.re) {   // renegociación tras un corte de red
        try { await pc.setRemoteDescription(p.sdp); await pc.setLocalDescription(await pc.createAnswer()); send('answer', { sdp: pc.localDescription.toJSON(), re: 1 }); } catch (e) {}
        return;
      }
      if (ev === 'offer' && o.role === 'callee' && !gotOffer) {
        gotOffer = true; clearInterval(readyT); makePc();
        await pc.setRemoteDescription(p.sdp); for (const q of iceQ) await addIce(q); iceQ = [];
        await pc.setLocalDescription(await pc.createAnswer()); send('answer', { sdp: pc.localDescription.toJSON() });
      }
      if (ev === 'answer' && o.role === 'caller' && pc && p.re && pc.signalingState === 'have-local-offer') { try { await pc.setRemoteDescription(p.sdp); } catch (e) {} return; }
      if (ev === 'answer' && o.role === 'caller' && pc && !pc.currentRemoteDescription) { await pc.setRemoteDescription(p.sdp); for (const q of iceQ) await addIce(q); iceQ = []; }
      if (ev === 'ice') { if (pc?.remoteDescription) addIce(p.c); else iceQ.push(p.c); }
    }
    async function end(state, silent) {
      if (done) return; done = true; c.state = 'ended';
      stopTone(); nativeStop(true); clearInterval(tick); clearTimeout(ringT); clearInterval(readyT); clearTimeout(c.rT);
      if (state) { send('bye', { r: state }); try { await o.rpc('call_set', { p_call: o.id, p_state: state, p_token: o.token || null }); } catch (e) {} }
      try { pc?.close(); } catch (e) {} mic?.getTracks().forEach(t => t.stop());
      setTimeout(() => { try { ch && o.sb.removeChannel(ch); } catch (e) {} }, 300);
      if (!state && !silent) setTimeout(() => el.remove(), 1400); else el.remove();
      if (cur === c) cur = null; o.onEnd?.();
    }
    c.end = end;
    c.remote = st => { if (o.role === 'caller' && st === 'answered') return;   // quien llama: «contestada» es la señal normal, no un aparato distinto
      if (!done && st !== 'ringing' && !pc && !c.answering) { status(st === 'answered' ? 'Contestada en otro aparato' : 'Llamada finalizada'); end(null); } };
    ch = o.sb.channel('call:' + o.id, { config: { broadcast: { self: false } } });
    ['ready', 'offer', 'answer', 'ice', 'bye'].forEach(ev => ch.on('broadcast', { event: ev }, m => onSignal(ev, m.payload || {})));
    const joined = new Promise(ok => ch.subscribe(s => { if (s === 'SUBSCRIBED') ok(); }));
    async function answer() {
      c.answering = true; clearTimeout(ringT); stopTone(); nativeStop(); status('Conectando…');   // al contestar se quita la cuenta atrás de «no contesta» (antes cortaba la llamada a los pocos segundos) buttons([{ k: 'end', t: 'Colgar', c: 'red', i: IC.down, f: () => end('ended') }]);
      if (!await getMic()) return;
      await joined; try { await o.rpc('call_set', { p_call: o.id, p_state: 'answered', p_token: o.token || null }); } catch (e) {}
      let n = 0; send('ready'); readyT = setInterval(() => { if (++n > 15 || gotOffer) return clearInterval(readyT); send('ready'); }, 1000);
      inCall();
    }
    c.answerNow = () => { if (!c.answering && !done) answer(); };
    if (o.role === 'caller') {
      status('Llamando…'); tone('back'); buttons([{ k: 'end', t: 'Colgar', c: 'red', i: IC.down, f: () => end('ended') }]);
      c.micP = getMic();
      ringT = setTimeout(() => { status('No contesta'); setTimeout(() => end('missed'), 1200); }, RING_MS);
    } else if (o.answer) { answer(); }
    else {
      status('Te está llamando…'); tone('in');
      buttons([{ k: 'no', t: 'Rechazar', c: 'red', i: IC.down, f: () => end('declined') }, { k: 'yes', t: 'Contestar', c: 'green', i: IC.up, f: answer }]);
      ringT = setTimeout(() => end(null, true), RING_MS);
    }
    return c;
  }
  window.S2CCall = { open, get current() { return cur; } };
})();
