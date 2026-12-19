@file:OptIn(ExperimentalWasmJsInterop::class, kotlin.io.encoding.ExperimentalEncodingApi::class)

package atc.web

import kotlin.js.ExperimentalWasmJsInterop

/**
 * Pilot audio synthesized on the server (Piper), played through a Web Audio radio chain: 300-3000 Hz band-pass,
 * light saturation and compression, a noise bed while the carrier is up, squelch clicks at both ends.
 * One frequency: transmissions queue and never overlap.
 */
object Voice {
    var enabled: Boolean = storedEnabled()
        set(v) { field = v; storeEnabled(v); if (!v) flush() else unlock() }

    init { installAudio() }

    /**
     * [url]: the server's WAV for one transmission. Fetching and decoding are browser promises (decodeAudioData runs
     * off the main thread), so nothing here holds up a frame of the scope.
     */
    fun play(url: String) = enqueue(url)

    /** Silences the radio now: what is playing stops, what is queued is dropped. */
    fun stopAll() = flush()
}

private fun storedEnabled(): Boolean = js("localStorage.getItem('atc-voice') !== 'off'")
private fun storeEnabled(on: Boolean): Unit = js("localStorage.setItem('atc-voice', on ? 'on' : 'off')")
private fun unlock(): Unit = js("window.__atcUnlock && window.__atcUnlock()")
private fun flush(): Unit = js("""{
    window.__atcEpoch = (window.__atcEpoch || 0) + 1;
    window.__atcQ = Promise.resolve();
    (window.__atcSrc || []).forEach(function (s) { try { s.stop(); } catch (e) {} });
    window.__atcSrc = [];
}""")

/** Browsers need a gesture before audio plays: create/resume the AudioContext on the first one. */
private fun installAudio(): Unit = js("""{
    var unlock = function () {
        try {
            window.__atcAc = window.__atcAc || new (window.AudioContext || window.webkitAudioContext)();
            if (window.__atcAc.state !== 'running') window.__atcAc.resume().then(function () { console.log('[voice] audio context', window.__atcAc.state); });
        } catch (e) { console.log('[voice] no audio context', e); }
    };
    window.__atcUnlock = unlock;
    document.addEventListener('pointerdown', unlock, true);
    document.addEventListener('keydown', unlock, true);
    window.__atcQ = Promise.resolve();
}""")

private fun enqueue(url: String): Unit = js("""{
    var ac = window.__atcAc;
    if (!ac) { console.log('[voice] no audio context yet (click or press a key first), skipping', url); return; }
    // Safari suspends ("interrupted") contexts on its own: try again on every transmission
    if (ac.state !== 'running') { console.log('[voice] audio context', ac.state, '- resuming'); ac.resume(); }
    // one second of noise, made once and looped: no per-transmission sample loops on the main thread
    if (!window.__atcNoise) {
        var n = ac.sampleRate, b = ac.createBuffer(1, n, ac.sampleRate), d = b.getChannelData(0);
        for (var i = 0; i < n; i++) d[i] = Math.random() * 2 - 1;
        window.__atcNoise = b;
    }
    var noise = function (sec) { var s = track(ac.createBufferSource()); s.buffer = window.__atcNoise; s.loop = true; return s; };
    var band = function (node) {
        var hp = ac.createBiquadFilter(); hp.type = 'highpass'; hp.frequency.value = 300;
        var lp = ac.createBiquadFilter(); lp.type = 'lowpass'; lp.frequency.value = 3000;
        node.connect(hp); hp.connect(lp); return lp;
    };
    var squelch = function (at, len, level) {
        var s = noise(len), g = ac.createGain();
        g.gain.setValueAtTime(level, at); g.gain.exponentialRampToValueAtTime(0.001, at + len);
        band(s).connect(g); g.connect(ac.destination); s.start(at); s.stop(at + len);
    };
    var decoded = fetch(url).then(function (r) {
        if (!r.ok) throw new Error('fetch ' + url + ' ' + r.status);
        return r.arrayBuffer();
    }).then(function (a) {
        // the callback form too: older Safari has no promise-returning decodeAudioData
        return new Promise(function (ok, fail) { var p = ac.decodeAudioData(a, ok, fail); if (p && p.then) p.then(ok, fail); });
    });
    var epoch = window.__atcEpoch || 0;
    var live = function () { return (window.__atcEpoch || 0) === epoch; };
    var track = function (n) { (window.__atcSrc = window.__atcSrc || []).push(n); n.onended = function () { var a = window.__atcSrc, i = a.indexOf(n); if (i >= 0) a.splice(i, 1); }; return n; };
    window.__atcQ = (window.__atcQ || Promise.resolve()).then(function () {
        if (!live()) return;
        return decoded.then(function (buf) {
            if (!live()) return;
            return new Promise(function (done) {
                var t0 = ac.currentTime + 0.05, key = 0.12;
                squelch(t0, 0.08, 0.35);                       // key-up click
                // voice: band-pass, soft clip, compressor
                var src = track(ac.createBufferSource()); src.buffer = buf;
                var shaper = ac.createWaveShaper(), curve = new Float32Array(1024);
                for (var i = 0; i < 1024; i++) { var x = i / 512 - 1; curve[i] = Math.tanh(2.2 * x) / Math.tanh(2.2); }
                shaper.curve = curve;
                var comp = ac.createDynamicsCompressor(); comp.threshold.value = -24; comp.ratio.value = 6;
                var vg = ac.createGain(); vg.gain.value = 0.9;
                band(src).connect(shaper); shaper.connect(comp); comp.connect(vg); vg.connect(ac.destination);
                src.start(t0 + key);
                // carrier noise bed under the voice
                var bed = noise(buf.duration + key + 0.1), bg = ac.createGain(); bg.gain.value = 0.025;
                band(bed).connect(bg); bg.connect(ac.destination); bed.start(t0); bed.stop(t0 + buf.duration + key + 0.1);
                var end = t0 + key + buf.duration;
                squelch(end, 0.16, 0.3);                      // squelch tail
                setTimeout(done, (end - ac.currentTime + 0.35) * 1000);
            });
        }).catch(function (e) { console.log('[voice] transmission dropped:', e && e.message || e); });
    });
}""")
