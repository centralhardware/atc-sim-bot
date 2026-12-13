@file:OptIn(ExperimentalWasmJsInterop::class)

package atc.web

import atc.protocol.pilotVoice
import kotlin.js.ExperimentalWasmJsInterop

/**
 * Pilot voices with the browser's speechSynthesis. Transmissions queue on one "frequency" so they never overlap;
 * each is framed by a short squelch burst (band-passed noise from Web Audio). The voice itself can't be routed
 * through Web Audio, so it is not filtered.
 */
object Voice {
    var enabled: Boolean = storedEnabled()
        set(v) { field = v; storeEnabled(v); if (!v) cancelAll() }

    init { installUnlock() }

    fun pilot(callsign: String?, text: String) {
        if (!enabled) return
        val v = pilotVoice(callsign ?: text)
        say(text, v.voiceSeed, v.pitch, v.rate)
    }
}

private fun storedEnabled(): Boolean = js("localStorage.getItem('atc-voice') !== 'off'")
private fun storeEnabled(on: Boolean): Unit = js("localStorage.setItem('atc-voice', on ? 'on' : 'off')")
private fun cancelAll(): Unit = js("{ if (window.speechSynthesis) speechSynthesis.cancel(); window.__atcQ = Promise.resolve(); }")

/** Browsers need a user gesture before audio: resume the AudioContext and speak an empty utterance (iOS) on the first one. */
private fun installUnlock(): Unit = js("""{
    var unlock = function () {
        try {
            window.__atcAc = window.__atcAc || new (window.AudioContext || window.webkitAudioContext)();
            window.__atcAc.resume();
            if (window.speechSynthesis) { var u = new SpeechSynthesisUtterance(''); u.volume = 0; speechSynthesis.speak(u); }
        } catch (e) {}
        document.removeEventListener('pointerdown', unlock, true);
        document.removeEventListener('keydown', unlock, true);
    };
    document.addEventListener('pointerdown', unlock, true);
    document.addEventListener('keydown', unlock, true);
    // Safari/Chrome load voices asynchronously
    if (window.speechSynthesis) {
        window.__atcVoices = speechSynthesis.getVoices();
        speechSynthesis.addEventListener('voiceschanged', function () { window.__atcVoices = speechSynthesis.getVoices(); });
    }
    window.__atcQ = Promise.resolve();
}""")

private fun say(text: String, seed: Int, pitch: Double, rate: Double): Unit = js("""{
    if (!window.speechSynthesis) return;
    var squelch = function (ms) {
        return new Promise(function (done) {
            var ac = window.__atcAc;
            if (!ac || ac.state !== 'running') { done(); return; }
            var n = Math.floor(ac.sampleRate * ms / 1000), buf = ac.createBuffer(1, n, ac.sampleRate), d = buf.getChannelData(0);
            for (var i = 0; i < n; i++) d[i] = (Math.random() * 2 - 1) * (1 - i / n);
            var src = ac.createBufferSource(); src.buffer = buf;
            var bp = ac.createBiquadFilter(); bp.type = 'bandpass'; bp.frequency.value = 1800; bp.Q.value = 0.9;
            var g = ac.createGain(); g.gain.value = 0.12;
            src.connect(bp); bp.connect(g); g.connect(ac.destination);
            src.onended = function () { done(); };
            src.start();
        });
    };
    window.__atcQ = (window.__atcQ || Promise.resolve()).then(function () {
        return squelch(110).then(function () {
            return new Promise(function (done) {
                var all = (window.__atcVoices && window.__atcVoices.length ? window.__atcVoices : speechSynthesis.getVoices());
                var en = all.filter(function (v) { return /^en[-_]/i.test(v.lang) || v.lang === 'en'; });
                var u = new SpeechSynthesisUtterance(text);
                if (en.length) u.voice = en[seed % en.length];
                u.lang = u.voice ? u.voice.lang : 'en-GB';
                u.pitch = pitch; u.rate = rate;
                var finished = false, fin = function () { if (!finished) { finished = true; done(); } };
                u.onend = fin; u.onerror = fin;
                setTimeout(fin, 2500 + text.length * 90); // Safari sometimes never fires onend
                speechSynthesis.speak(u);
            });
        }).then(function () { return squelch(150); });
    });
}""")
