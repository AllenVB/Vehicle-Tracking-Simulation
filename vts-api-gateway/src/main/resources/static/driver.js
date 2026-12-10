/*
 * FleetFlow — Sürücü uygulaması (web/PWA).
 *
 * Katman 1a: plaka + model + şifre ile araca giriş, tek-oturum kilidi (X-Device-Session),
 * telefon GPS'ini ≤1/sn gateway'e (/api/v1/track) gönderme. Backend sözleşmeleri native
 * Android app'e birebir taşınabilecek şekilde ayrık tutuldu.
 *
 * Web'in sınırı (bilinçli): tarayıcı, sayfa/uygulama tamamen kapandığında arka planda GPS
 * gönderemez. Ekran açıkken Wake Lock ile uyanık kalır; gerçek "foreground service" native
 * sürümde gelecek. Çevrimdışıyken ölçümler dayanıklı IndexedDB'de birikir (tarayıcı kapansa
 * da kalır) ve bağlantı gelince paket halinde /api/v1/track/batch'e boşaltılır (Store & Forward).
 */
(function () {
  "use strict";

  var $ = function (id) { return document.getElementById(id); };
  var MIN_INTERVAL_MS = 1000;
  var QUEUE_KEY = "vts_driver_queue";
  var SESSION_KEY = "vts_driver_session";

  // Telefonu tanımlayan kalıcı kimlik — hangi cihazın araca kilitlendiğini belirler.
  var deviceId = localStorage.getItem("vts_device_key");
  if (!deviceId) {
    deviceId = (crypto.randomUUID ? crypto.randomUUID()
      : "d-" + Date.now() + "-" + Math.random().toString(16).slice(2));
    localStorage.setItem("vts_device_key", deviceId);
  }

  var session = null;        // { sessionToken, imei, plate, model }
  var watchId = null;
  var wakeLock = null;
  var lastSentAt = 0;
  var lastFix = null;        // { lat, lon, t } — kaynak hızı yoksa hız türetmek için
  var sentCount = 0;
  var battery = null;

  // 1d — akıllı hız limiti (client): Overpass'tan yol limiti, hücre önbelleği, tolerans.
  var SPEED_CACHE_KEY = "vts_speedcache";
  var OVERPASS_MIN_MS = 12000;    // Overpass'a en sık istek aralığı (maliyet/rate-limit)
  var OVER_TOLERANCE_MS = 15000;  // kesintisiz aşım süresi — anlık ceza yok
  var SPEED_NOISE = 3;            // km/s GPS gürültü payı
  var speedLimit = null;          // bilinen limit (km/s) veya null
  var overStart = 0, overWarned = false, lastOverpassAt = 0;
  var speedCache = loadSpeedCache();

  // ── QR / derin bağlantı ile plaka+model ön-doldurma ───────────────────────
  var qs = new URLSearchParams(location.search);
  if (qs.get("plate")) $("plate").value = qs.get("plate");

  // Pil seviyesini (varsa) izle — telemetriye eklenir.
  if (navigator.getBattery) {
    navigator.getBattery().then(function (b) { battery = b; }).catch(function () {});
  }

  // Çevrimdışı depo erken kurulur: resume() sayfa yüklenince flushBacklog çağırabilir.
  // (idbQueue/lsQueue/migrateLegacyQueue aşağıda function declaration — hoist edilir.)
  var BATCH_SIZE = 200;
  var Q = ("indexedDB" in window) ? idbQueue() : lsQueue();
  migrateLegacyQueue();

  // ── Giriş ─────────────────────────────────────────────────────────────────
  $("loginBtn").onclick = function () { doLogin(); };
  $("password").addEventListener("keydown", function (e) { if (e.key === "Enter") doLogin(); });
  $("msgSend").onclick = function () { sendText($("msgInput").value); };
  $("msgInput").addEventListener("keydown", function (e) { if (e.key === "Enter") sendText($("msgInput").value); });
  $("msgMic").onclick = function () { toggleRecord($("msgMic"), sendDriverAudio); };

  // viaBio: kimlik bilgileri biyometrik kasadan geldi (bkz. bioLogin). Sunucu 401 derse
  // kayıtlı şifre artık geçersizdir → hızlı giriş kapatılır, sürücü şifreyle girer.
  function doLogin(viaBio) {
    viaBio = viaBio === true;
    var err = $("loginErr"); err.textContent = "";
    var plate = $("plate").value.trim();
    var password = $("password").value;
    if (!plate || !password) { err.textContent = "Plaka ve şifre gerekli."; return; }
    $("loginBtn").disabled = true;

    fetch("/api/v1/track/login", {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ plate: plate, password: password, deviceId: deviceId })
    }).then(function (r) {
      if (r.status === 401) {
        if (viaBio) { disableBio(); $("password").value = ""; throw new Error("Şifre değişmiş olabilir — hızlı giriş kapatıldı, şifrenle gir."); }
        throw new Error("Plaka veya şifre hatalı.");
      }
      if (r.status === 409) throw new Error("Bu araçta şu an başka bir cihaz aktif. Biraz sonra tekrar dene.");
      if (!r.ok) throw new Error("Giriş başarısız. Bağlantını kontrol et.");
      return r.json();
    }).then(function (d) {
      session = { sessionToken: d.sessionToken, imei: d.imei, plate: d.plate, model: d.model };
      localStorage.setItem(SESSION_KEY, JSON.stringify(session));
      $("password").value = "";                       // şifre formda bekletilmesin
      enterTracking();
      if (!viaBio) offerBioEnroll(plate, password);   // şifreyle girdiyse hızlı girişi teklif et
    }).catch(function (e) {
      err.textContent = e.message || "Giriş başarısız.";
      $("loginBtn").disabled = false;
    });
  }

  // Sayfa yeniden yüklendiğinde geçerli oturumu sürdür (token backend'de hâlâ canlıysa).
  // DOSYA SONUNDA çağrılır: burada senkron çalışırsa aşağıdaki `var X_POLL_MS = …`
  // atamaları henüz yapılmamış olur → setInterval(fn, undefined) ≈ 0 ms'lik polling
  // ve timer handle'ı sonradan null'a ezilir (logout'ta durdurulamaz).
  function resume() {
    var raw = localStorage.getItem(SESSION_KEY);
    if (!raw) return;
    try { session = JSON.parse(raw); } catch (e) { return; }
    if (session && session.sessionToken) enterTracking();
  }

  // ── Takip ─────────────────────────────────────────────────────────────────
  function enterTracking() {
    $("loginView").classList.add("hidden");
    $("trackView").classList.remove("hidden");
    $("platePill").textContent = session.plate || "";
    $("loginBtn").disabled = false;
    setStatus("wait", "Konum bekleniyor…");
    initTabs();
    showTab("tabDrive", true);
    requestWakeLock();
    startGps();
    flushBacklog();
    updateQueued();
    loadReplyOptions();
    startMessages();
    startBroadcasts();
    startMaintenance();
    startJob();
    startScore();
    buildInspection();
  }

  $("stopBtn").onclick = function () {
    showDriveSummary();
    fetch("/api/v1/track/logout", {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ sessionToken: session && session.sessionToken }), keepalive: true
    }).catch(function () {});
    stopGps();
    stopMessages();
    stopBroadcasts();
    stopMaintenance();
    stopJob();
    stopScore();
    releaseWakeLock();
    localStorage.removeItem(SESSION_KEY);
    session = null;
    $("trackView").classList.add("hidden");
    $("loginView").classList.remove("hidden");
    $("password").value = "";
    initBioLogin(false);
  };

  // Konum izni reddedildiyse: ayarlardan izin verip yeniden dene.
  $("permRetry").onclick = function () {
    showPerm(false);
    stopGps();
    setStatus("wait", "Konum bekleniyor…");
    startGps();
  };

  // APK (Capacitor) içinde native arka plan GPS'i, tarayıcıda klasik watchPosition kullan.
  var capWatcherId = null;
  function inCapacitor() {
    return !!(window.Capacitor && window.Capacitor.isNativePlatform && window.Capacitor.isNativePlatform());
  }
  function bgGeo() {
    var C = window.Capacitor; if (!C) return null;
    if (C.Plugins && C.Plugins.BackgroundGeolocation) return C.Plugins.BackgroundGeolocation;
    return C.registerPlugin ? C.registerPlugin("BackgroundGeolocation") : null;
  }
  function startGps() {
    if (inCapacitor()) { startBgGps(); return; }
    if (!navigator.geolocation) { setStatus("off", "Bu cihaz konum desteklemiyor."); return; }
    watchId = navigator.geolocation.watchPosition(onPos, onErr, {
      enableHighAccuracy: true, maximumAge: 1000, timeout: 15000
    });
  }
  // Native: foreground service ile ekran kapalıyken de konum gelir; her fix onPos'a beslenir.
  function startBgGps() {
    var Bg = bgGeo();
    if (!Bg) { setStatus("off", "Konum servisi yüklenemedi."); return; }
    Bg.addWatcher({
      backgroundMessage: "Konumun sürüş boyunca paylaşılıyor.",
      backgroundTitle: "FleetFlow — Takip aktif",
      requestPermissions: true,
      stale: false,
      distanceFilter: 8
    }, function (location, error) {
      if (error) { if (error.code === "NOT_AUTHORIZED") onErr({ code: 1 }); return; }
      if (!location) return;
      onPos({
        coords: { latitude: location.latitude, longitude: location.longitude,
                  accuracy: location.accuracy, speed: location.speed },
        timestamp: location.time || Date.now()
      });
    }).then(function (id) { capWatcherId = id; })
      .catch(function () { setStatus("off", "Konum başlatılamadı."); });
  }

  function stopGps() {
    if (watchId != null) { navigator.geolocation.clearWatch(watchId); watchId = null; }
    if (capWatcherId != null) { var Bg = bgGeo(); if (Bg) Bg.removeWatcher({ id: capWatcherId }); capWatcherId = null; }
  }

  function onErr(e) {
    setStatus("off", e.code === 1 ? "Konum izni verilmedi." : "Konum alınamıyor.");
    setGpsOff();
    showPerm(true);
  }
  function showPerm(show) { $("permBanner").classList.toggle("hidden", !show); }

  function onPos(pos) {
    var c = pos.coords;
    showPerm(false);
    var now = Date.now();
    var speedKmh = speedFrom(c, pos.timestamp);

    $("mSpeed").textContent = speedKmh == null ? "–" : speedKmh;
    setSpeedGauge(speedKmh);
    $("mAcc").textContent = c.accuracy == null ? "–" : Math.round(c.accuracy);
    setGpsChip(c.accuracy);
    updateMap(c.latitude, c.longitude, speedKmh);
    checkSpeedLimit(c.latitude, c.longitude, speedKmh);

    if (now - lastSentAt < MIN_INTERVAL_MS) return;   // ≤1/sn kıs
    lastSentAt = now;

    var fix = {
      imei: session.imei,
      ts: new Date(pos.timestamp).toISOString(),
      lat: c.latitude, lon: c.longitude,
      speedKmh: speedKmh,
      heading: (c.heading != null && !isNaN(c.heading)) ? Math.round(c.heading) % 360 : null,
      accuracy: c.accuracy != null ? c.accuracy : null,
      battery: battery ? Math.round(battery.level * 100) : null
    };
    sendFix(fix);
  }

  // Kaynak hızı yoksa (coords.speed null), ardışık iki konumdan türet.
  function speedFrom(c, tsMs) {
    if (c.speed != null && !isNaN(c.speed) && c.speed >= 0) {
      lastFix = { lat: c.latitude, lon: c.longitude, t: tsMs };
      return Math.min(400, Math.round(c.speed * 3.6));
    }
    var v = null;
    if (lastFix) {
      var dt = (tsMs - lastFix.t) / 1000;
      if (dt > 0.3) {
        var d = haversine(lastFix.lat, lastFix.lon, c.latitude, c.longitude);
        v = Math.min(400, Math.round((d / dt) * 3.6));
      }
    }
    lastFix = { lat: c.latitude, lon: c.longitude, t: tsMs };
    return v;
  }

  function haversine(la1, lo1, la2, lo2) {
    var R = 6371000, rad = Math.PI / 180;
    var dLa = (la2 - la1) * rad, dLo = (lo2 - lo1) * rad;
    var a = Math.sin(dLa / 2) * Math.sin(dLa / 2) +
      Math.cos(la1 * rad) * Math.cos(la2 * rad) * Math.sin(dLo / 2) * Math.sin(dLo / 2);
    return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  }

  // ── Akıllı hız limiti (Overpass + hücre önbelleği + tolerans) ─────────────
  // Yolun hız limiti OSM'den (Overpass) çekilir ve ~110m'lik hücrelerde önbelleğe
  // alınır (aynı yolda tekrar sorgu yok → API maliyeti düşer). Aşım ANLIK
  // cezalandırılmaz: kesintisiz OVER_TOLERANCE_MS boyunca aşılırsa sürücü uyarılır.
  // Bu bir sürücü UYARISIDIR; resmi ihlal kararını backend kural motoru verir.
  var HW_DEFAULT = {
    motorway: 120, motorway_link: 80, trunk: 90, trunk_link: 70,
    primary: 90, primary_link: 50, secondary: 70, secondary_link: 50,
    tertiary: 60, tertiary_link: 40, residential: 50, living_street: 20,
    service: 20, unclassified: 50
  };

  function loadSpeedCache() {
    try { return JSON.parse(localStorage.getItem(SPEED_CACHE_KEY) || "{}"); } catch (e) { return {}; }
  }
  function cellKey(lat, lon) { return lat.toFixed(3) + "," + lon.toFixed(3); }   // ~110m ızgara

  function checkSpeedLimit(lat, lon, speedKmh) {
    var key = cellKey(lat, lon);
    if (Object.prototype.hasOwnProperty.call(speedCache, key)) {
      speedLimit = speedCache[key];                 // önbellekten (null = bilinmiyor)
    } else if (navigator.onLine && Date.now() - lastOverpassAt > OVERPASS_MIN_MS) {
      lastOverpassAt = Date.now();
      fetchOverpass(lat, lon, key);
    }
    setLimitUI();
    if (speedKmh != null) evaluateOverspeed(speedKmh);
  }

  function fetchOverpass(lat, lon, key) {
    var q = "[out:json][timeout:8];way(around:30," + lat + "," + lon + ")[highway];out tags 8;";
    fetch("https://overpass-api.de/api/interpreter", {
      method: "POST", headers: { "Content-Type": "text/plain" }, body: "data=" + encodeURIComponent(q)
    }).then(function (r) { return r.ok ? r.json() : null; })
      .then(function (d) {
        var limit = d ? bestLimit(d.elements || []) : null;
        speedCache[key] = limit;                    // null da saklanır: hücre tekrar sorgulanmaz
        try { localStorage.setItem(SPEED_CACHE_KEY, JSON.stringify(speedCache)); } catch (e) {}
        speedLimit = limit; setLimitUI();
      }).catch(function () {});
  }

  // Önce maxspeed etiketli yolu; yoksa yakındaki en büyük highway sınıfının varsayılanı.
  function bestLimit(els) {
    for (var i = 0; i < els.length; i++) {
      var v = parseMaxspeed(els[i].tags);
      if (v) return v;
    }
    var best = null;
    for (var j = 0; j < els.length; j++) {
      var t = els[j].tags || {}, d = HW_DEFAULT[t.highway];
      if (d && (best == null || d > best)) best = d;
    }
    return best;
  }

  function parseMaxspeed(tags) {
    if (!tags || !tags.maxspeed) return null;
    var ms = String(tags.maxspeed);
    if (/mph/i.test(ms)) { var n = parseInt(ms, 10); return n ? Math.round(n * 1.60934) : null; }
    var k = parseInt(ms, 10);
    return k ? k : null;                             // "RO:urban" gibi sayısal olmayan → yok say
  }

  // Hız göstergesi: 270°'lik yay; ölçek limitin %30 fazlası (limit yoksa sabit tavan).
  var GAUGE_ARC = 245;              // 2π·52 · 0.75 ≈ 245 (driver.html .gauge r=52)
  var GAUGE_DEFAULT_MAX = 130;      // km/s — limit bilinmiyorken ölçek tavanı
  var GAUGE_LIMIT_HEADROOM = 1.3;
  var lastGaugeSpeed = null;
  function setSpeedGauge(kmh) {
    lastGaugeSpeed = kmh;
    var arc = $("speedArc"); if (!arc) return;
    var max = speedLimit ? speedLimit * GAUGE_LIMIT_HEADROOM : GAUGE_DEFAULT_MAX;
    var f = kmh == null ? 0 : Math.max(0, Math.min(1, kmh / max));
    arc.style.strokeDasharray = (GAUGE_ARC * f).toFixed(1) + " 400";
    arc.style.opacity = f > 0 ? "1" : "0";   // 0'da yuvarlak uç tek nokta olarak kalmasın
  }

  function updateNetMetric() {
    var el = $("mNet"); if (!el) return;
    el.textContent = navigator.onLine ? "Çevrimiçi" : "Çevrimdışı";
    el.style.color = navigator.onLine ? "var(--ok)" : "var(--warn)";
  }

  function setLimitUI() {
    setSpeedGauge(lastGaugeSpeed);   // ölçek limite bağlı: limit değişince yayı yeniden çiz
    $("mLimit").textContent = "Limit: " + (speedLimit ? speedLimit + " km/s" : "–");
    var ml = $("mapLimit"); if (ml) ml.textContent = speedLimit ? speedLimit : "–";
  }

  function evaluateOverspeed(speedKmh) {
    if (speedLimit && speedKmh > speedLimit + SPEED_NOISE) {
      if (!overStart) overStart = Date.now();
      if (Date.now() - overStart >= OVER_TOLERANCE_MS) {
        $("speedTile").classList.add("over");
        $("mapSpeedChip").classList.add("over");
        if (!overWarned) {
          overWarned = true;
          if (navigator.vibrate) navigator.vibrate([200, 100, 200]);
          speak("Hız limitini aştınız");
        }
      }
    } else {
      overStart = 0; overWarned = false;
      $("speedTile").classList.remove("over");
      $("mapSpeedChip").classList.remove("over");
    }
  }

  // ── Çevrimdışı depo (Store & Forward): IndexedDB, localStorage'a fallback ──
  // Aynı arayüz (add/take/remove/count) iki uygulamayı gizler; üstteki tek satır
  // hangisinin kullanılacağını seçer.
  function idbQueue() {
    var DB_NAME = "vts-driver", STORE = "queue", dbP = null;
    function db() {
      if (dbP) return dbP;
      dbP = new Promise(function (res, rej) {
        var r = indexedDB.open(DB_NAME, 1);
        r.onupgradeneeded = function () { r.result.createObjectStore(STORE, { keyPath: "id", autoIncrement: true }); };
        r.onsuccess = function () { res(r.result); };
        r.onerror = function () { rej(r.error); };
      });
      return dbP;
    }
    return {
      add: function (fix) {
        return db().then(function (d) { return new Promise(function (res, rej) {
          var tx = d.transaction(STORE, "readwrite"); tx.objectStore(STORE).add({ fix: fix });
          tx.oncomplete = function () { res(); }; tx.onerror = function () { rej(tx.error); };
        }); });
      },
      take: function (n) {
        return db().then(function (d) { return new Promise(function (res, rej) {
          var out = [], cur = d.transaction(STORE, "readonly").objectStore(STORE).openCursor();
          cur.onsuccess = function () {
            var c = cur.result;
            if (c && out.length < n) { out.push({ id: c.key, fix: c.value.fix }); c.continue(); } else res(out);
          };
          cur.onerror = function () { rej(cur.error); };
        }); });
      },
      remove: function (ids) {
        return db().then(function (d) { return new Promise(function (res, rej) {
          var tx = d.transaction(STORE, "readwrite"), s = tx.objectStore(STORE);
          ids.forEach(function (id) { s.delete(id); });
          tx.oncomplete = function () { res(); }; tx.onerror = function () { rej(tx.error); };
        }); });
      },
      count: function () {
        return db().then(function (d) { return new Promise(function (res, rej) {
          var req = d.transaction(STORE, "readonly").objectStore(STORE).count();
          req.onsuccess = function () { res(req.result); }; req.onerror = function () { rej(req.error); };
        }); });
      }
    };
  }

  function lsQueue() {
    function read() { try { return JSON.parse(localStorage.getItem(QUEUE_KEY) || "[]"); } catch (e) { return []; } }
    function write(a) { localStorage.setItem(QUEUE_KEY, JSON.stringify(a)); }
    return {
      add: function (fix) { var a = read(); a.push(fix); if (a.length > 5000) a = a.slice(-5000); write(a); return Promise.resolve(); },
      take: function (n) { return Promise.resolve(read().slice(0, n).map(function (fix, i) { return { id: i, fix: fix }; })); },
      remove: function (ids) { write(read().slice(ids.length)); return Promise.resolve(); },   // hep baştan boşaltılır
      count: function () { return Promise.resolve(read().length); }
    };
  }

  // 1a'nın localStorage kuyruğunda kalan ölçümleri IndexedDB'ye taşı (bir kereliğine).
  function migrateLegacyQueue() {
    if (!("indexedDB" in window)) return;
    var old;
    try { old = JSON.parse(localStorage.getItem(QUEUE_KEY) || "[]"); } catch (e) { old = []; }
    if (!old.length) return;
    old.reduce(function (p, fix) { return p.then(function () { return Q.add(fix); }); }, Promise.resolve())
      .then(function () { localStorage.removeItem(QUEUE_KEY); updateQueued(); })
      .catch(function () {});
  }

  // ── Gönderim ──────────────────────────────────────────────────────────────
  function sendFix(fix) {
    if (!navigator.onLine) { enqueue(fix); return; }
    post(fix).then(function (res) {
      if (res === "taken") return sessionLost();
      sentCount++; $("mSent").textContent = sentCount;
      setStatus("live", "Canlı — konum gönderiliyor");
      flushBacklog();   // fırsat buldukça biriken çevrimdışı veriyi paket halinde gönder
    }).catch(function () {
      enqueue(fix);
      setStatus("warn", "Bağlantı yok — konum yerelde birikiyor");
    });
  }

  // Tek (canlı) ölçüm. 409 → oturum devralındı ("taken"); diğer hatalar → reject.
  function post(fix) {
    return fetch("/api/v1/track", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Device-Session": session.sessionToken },
      body: JSON.stringify(fix), keepalive: true
    }).then(function (r) {
      if (r.status === 409) return "taken";
      if (!r.ok) throw new Error("HTTP " + r.status);
      return "ok";
    });
  }

  // Biriken ölçümleri toplu gönder (keepalive yok — paket 64KB'ı aşabilir).
  function postBatch(fixes) {
    return fetch("/api/v1/track/batch", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Device-Session": session.sessionToken },
      body: JSON.stringify(fixes)
    }).then(function (r) {
      if (r.status === 409) return "taken";
      if (!r.ok) throw new Error("HTTP " + r.status);
      return "ok";
    });
  }

  function sessionLost() {
    setStatus("off", "Bu araca başka bir cihaz giriş yaptı.");
    stopGps();
    stopMessages();
    stopBroadcasts();
    stopMaintenance();
    stopJob();
    stopScore();
    releaseWakeLock();
    localStorage.removeItem(SESSION_KEY);
    setTimeout(function () {
      $("trackView").classList.add("hidden");
      $("loginView").classList.remove("hidden");
      $("loginErr").textContent = "Oturum başka bir cihazda açıldı. Tekrar giriş yap.";
      initBioLogin(false);
    }, 2500);
  }

  function enqueue(fix) { Q.add(fix).then(updateQueued).catch(function () {}); }
  function updateQueued() { Q.count().then(function (n) { $("mQueued").textContent = n; }).catch(function () {}); }

  // Biriken veriyi bağlantı gelince paketler halinde boşalt.
  var flushing = false;
  function flushBacklog() {
    if (flushing || !session || !navigator.onLine) return;
    flushing = true;
    Q.take(BATCH_SIZE).then(function (items) {
      if (!items.length) { flushing = false; return; }
      return postBatch(items.map(function (it) { return it.fix; })).then(function (res) {
        if (res === "taken") { flushing = false; return sessionLost(); }
        return Q.remove(items.map(function (it) { return it.id; })).then(function () {
          sentCount += items.length; $("mSent").textContent = sentCount;
          updateQueued();
          flushing = false;
          flushBacklog();   // kuyruk bitene kadar devam
        });
      });
    }).catch(function () { flushing = false; });   // hâlâ çevrimdışı/hata → sonra tekrar dener
  }

  window.addEventListener("online", flushBacklog);

  // ── Durum + Wake Lock ─────────────────────────────────────────────────────
  function setStatus(kind, text) {
    var pill = $("statusPill");
    pill.className = "pill " + ({ live: "live", warn: "warnp", off: "offp", wait: "" }[kind] || "");
    $("statusText").textContent = text;
    var hint = kind === "off"
      ? "Sürüşe devam için sorunu giderip tekrar dene."
      : "Ekran açık kaldığı sürece konum gönderilir.";
    $("hint").textContent = hint;
  }

  function requestWakeLock() {
    if (!("wakeLock" in navigator)) return;
    navigator.wakeLock.request("screen").then(function (w) { wakeLock = w; }).catch(function () {});
  }
  function releaseWakeLock() { if (wakeLock) { wakeLock.release().catch(function () {}); wakeLock = null; } }
  document.addEventListener("visibilitychange", function () {
    if (document.visibilityState === "visible" && session && !wakeLock) requestWakeLock();
  });

  // ── Mesajlaşma: merkezden gelen mesajları TTS ile oku + tek-tık yanıt ──────
  var MSG_POLL_MS = 5000;
  var msgTimer = null;
  var msgEmpty = true;   // "Henüz mesaj yok." yer tutucusu hâlâ duruyor mu

  function startMessages() {
    if (msgTimer) clearInterval(msgTimer);   // idempotent: çift interval → çift/üçlü mesaj olmasın
    loadDriverHistory().then(function () {
      pollMessages();
      msgTimer = setInterval(pollMessages, MSG_POLL_MS);
    });
  }

  // Tam sohbet geçmişini yükle (iki yön, kronolojik) + merkez mesajlarını "görüldü" işaretle,
  // böylece hemen ardından çalışan poll onları TEKRAR getirmez (tekrar okumaz/basmaz).
  function loadDriverHistory() {
    if (!session) return Promise.resolve();
    return fetch("/api/v1/track/history", { headers: { "X-Device-Session": session.sessionToken } })
      .then(function (r) { return r.ok ? r.json() : []; })
      .then(function (list) {
        var box = $("msgList"); box.innerHTML = "";
        if (!list || !list.length) { box.innerHTML = '<div class="note" style="text-align:left">Henüz mesaj yok.</div>'; msgEmpty = true; return; }
        msgEmpty = false;
        list.forEach(function (m) { appendMsg(m, m.direction === "FROM_DRIVER"); });
      })
      .catch(function () {});
  }
  function stopMessages() {
    if (msgTimer) { clearInterval(msgTimer); msgTimer = null; }
    if (window.speechSynthesis) speechSynthesis.cancel();
  }

  var polling = false;
  function pollMessages() {
    if (!session || !navigator.onLine || polling) return;   // örtüşen poll'leri engelle
    polling = true;
    fetch("/api/v1/track/messages", { headers: { "X-Device-Session": session.sessionToken } })
      .then(function (r) {
        if (r.status === 401) { sessionLost(); return []; }
        if (!r.ok) return [];
        return r.json();
      })
      .then(function (list) {
        (list || []).forEach(function (m) { appendMsg(m, false); if (!m.audio) speak(m.body); });
      })
      .catch(function () {})
      .then(function () { polling = false; });
  }

  function appendMsg(m, mine) {
    var box = $("msgList");
    if (msgEmpty) { box.innerHTML = ""; msgEmpty = false; }
    var el = document.createElement("div");
    el.className = "msg" + (mine ? " me" : "");
    var head = document.createElement("div"); head.className = "cat";
    var t = m.at ? new Date(m.at).toLocaleString("tr-TR", { day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit" }) : "";
    head.textContent = (mine ? "Sen" : "Merkez") + (t ? " · " + t : "");
    var body = document.createElement("div"); body.className = "body";
    if (m.audio) {
      var au = document.createElement("audio"); au.controls = true; au.preload = "metadata";
      au.src = "/api/v1/track/audio/" + m.audio; au.style.maxWidth = "210px"; au.style.height = "40px";
      body.appendChild(au);
    } else { body.textContent = m.body || ""; }
    el.appendChild(head); el.appendChild(body);
    box.appendChild(el);
    box.scrollTop = box.scrollHeight;
  }

  // Türkçe sesli okuma. Uygun bir tr-TR sesi varsa onu seçer.
  function speak(text) {
    if (!text || !window.speechSynthesis) return;
    var u = new SpeechSynthesisUtterance(text);
    u.lang = "tr-TR";
    var tr = speechSynthesis.getVoices().filter(function (v) { return /tr/i.test(v.lang); })[0];
    if (tr) u.voice = tr;
    speechSynthesis.speak(u);
  }

  function loadReplyOptions() {
    fetch("/api/v1/track/reply-options")
      .then(function (r) { return r.ok ? r.json() : []; })
      .then(function (opts) {
        var box = $("replies"); box.innerHTML = "";
        (opts || []).forEach(function (o) {
          var b = document.createElement("button");
          b.type = "button"; b.textContent = o.label;
          b.onclick = function () { sendText(o.label, b); };
          box.appendChild(b);
        });
      }).catch(function () {});
  }

  // Sürücü → merkez mesajı. Serbest metin ya da hızlı-yanıt çipi; ikisi de aynı uca gider.
  function sendText(text, btn) {
    text = (text || "").trim();
    if (!text || !session) return;
    if (btn) btn.disabled = true;
    fetch("/api/v1/track/message", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Device-Session": session.sessionToken },
      body: JSON.stringify({ text: text })
    }).then(function (r) {
      if (r.status === 401) return sessionLost();
      if (r.ok) { appendMsg({ body: text, at: new Date().toISOString() }, true); $("msgInput").value = ""; }
    }).catch(function () {}).then(function () { if (btn) btn.disabled = false; });
  }

  // ── Sesli mesaj kaydı (MediaRecorder) + gönderme ─────────────────────────
  var mediaRec = null, recChunks = [];
  function toggleRecord(btn, onDone) {
    if (mediaRec && mediaRec.state === "recording") { mediaRec.stop(); return; }
    if (!navigator.mediaDevices || !window.MediaRecorder) { alert("Bu cihaz ses kaydını desteklemiyor."); return; }
    navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true, channelCount: 1 } }).then(function (stream) {
      recChunks = [];
      var opts = (window.MediaRecorder && MediaRecorder.isTypeSupported && MediaRecorder.isTypeSupported("audio/webm;codecs=opus"))
        ? { mimeType: "audio/webm;codecs=opus", audioBitsPerSecond: 128000 } : {};
      mediaRec = new MediaRecorder(stream, opts);
      mediaRec.ondataavailable = function (e) { if (e.data && e.data.size) recChunks.push(e.data); };
      var to = setTimeout(function () { if (mediaRec && mediaRec.state === "recording") mediaRec.stop(); }, 60000);
      mediaRec.onstop = function () {
        clearTimeout(to); stream.getTracks().forEach(function (t) { t.stop(); }); btn.classList.remove("recording");
        var blob = new Blob(recChunks, { type: (mediaRec && mediaRec.mimeType) || "audio/webm" }); mediaRec = null;
        if (blob.size) onDone(blob);
      };
      mediaRec.start(); btn.classList.add("recording");
    }).catch(function () { alert("Mikrofon izni gerekli."); });
  }
  function sendDriverAudio(blob) {
    if (!session) return;
    var fd = new FormData(); fd.append("file", blob, "voice.webm");
    fetch("/api/v1/track/audio", { method: "POST", headers: { "X-Device-Session": session.sessionToken }, body: fd })
      .then(function (r) {
        if (r.status === 401) return sessionLost();
        return r.ok ? r.json() : null;
      })
      .then(function (d) { if (d && d.audio) appendMsg({ body: "🎤 Sesli mesaj", at: d.at, audio: d.audio }, true); })
      .catch(function () {});
  }

  // ── Sekmeler: Instagram tarzı yatay pager ─────────────────────────────────
  // Ana sekme (Sürüş) ortada, yardımcılar iki yanda. Sayfalar parmağı birebir takip
  // eder; bırakınca hıza göre bir sonraki/önceki sayfaya "fırlatılır" ve yay (spring)
  // fiziğiyle yerine oturur. Footer'daki sıvı gösterge aynı sürekli konumu (pos) izler:
  // iki sekme arasında uzar, ortadaki ana küreye gelince onun içinde "erir".
  var TAB_ORDER = ["tabMsg", "tabMap", "tabDrive", "tabAnnounce", "tabMaintenance"];
  var MAIN_IDX = 2;                 // tabDrive — HTML'deki nav sırasıyla aynı olmalı
  var EDGE_PX = 26;                 // haritada sayfa kaydırmak için kenardan başlama payı
  var LOCK_PX = 8;                  // yatay/dikey karar eşiği
  var FLICK_VEL = 0.45;             // sayfa/sn — bunun üstü "fırlatma" sayılır
  var RUBBER = 0.3;                 // ilk/son sayfada lastik direnci
  var SPRING_K = 210, SPRING_C = 25; // hafif alt-sönümlü yay: küçük, sıvımsı aşma
  var BLOB_W = 60;                  // CSS .navBlob genişliği ile aynı
  var COMPACT_AT_PX = 28;           // sayfa bu kadar kayınca üst barda küçük başlık belirir

  var pager = { pos: MAIN_IDX, vel: 0, target: MAIN_IDX, raf: 0, cur: null };
  var navCenters = [], navBtns = [], renderQueued = false, lastActiveIdx = -1;
  var accentRgb = [], tints = [];   // sayfa vurgu renkleri (CSS'ten okunur) + ortam ışığı katmanları
  var tabsInit = false;

  function currentTabId() { return pager.cur || TAB_ORDER[MAIN_IDX]; }
  function reducedMotion() {
    return window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  }
  function clampIdx(i) { return Math.max(0, Math.min(TAB_ORDER.length - 1, i)); }

  function initTabs() {
    if (tabsInit) return; tabsInit = true;
    navBtns = TAB_ORDER.map(function (id) { return document.querySelector('.navBtn[data-tab="' + id + '"]'); });
    navBtns.forEach(function (b, i) {
      if (b) b.onclick = function () { showTab(TAB_ORDER[i]); };
    });
    var rc = $("mapRecenter");
    if (rc) rc.onclick = function () {
      mapFollow = true;
      if (mapReady && meMarker) lmap.setView(meMarker.getLatLng(), Math.max(lmap.getZoom(), 16));
    };
    initPagerGestures();
    measureNav();
    // Vurgu renklerinin tek kaynağı CSS (#tabX { --accent-rgb }); burada yalnızca okunur.
    accentRgb = TAB_ORDER.map(function (id) {
      var v = getComputedStyle($(id)).getPropertyValue("--accent-rgb");
      var c = v.split(",").map(function (x) { return parseFloat(x); });
      return c.length === 3 && c.every(isFinite) ? c : null;
    });
    tints = TAB_ORDER.map(function (id) { return document.querySelector('.aurora .tint[data-tab="' + id + '"]'); });
    TAB_ORDER.forEach(function (id) {
      var el = $(id); if (el) el.addEventListener("scroll", updateTopBar, { passive: true });
    });
    window.addEventListener("resize", function () { measureNav(); renderPager(); });
    if (document.fonts && document.fonts.ready) document.fonts.ready.then(function () { measureNav(); renderPager(); });
  }

  function measureNav() {
    navCenters = navBtns.map(function (b) { return b ? b.offsetLeft + b.offsetWidth / 2 : 0; });
  }

  function scheduleRender() {
    if (renderQueued) return;
    renderQueued = true;
    requestAnimationFrame(function () { renderQueued = false; renderPager(); });
  }

  // Tek kaynak: pager.pos (ör. 1.37 = Harita ile Sürüş arasında). Her şey ondan çizilir.
  function renderPager() {
    var p = pager.pos, n = TAB_ORDER.length;
    TAB_ORDER.forEach(function (id, i) {
      var el = $(id); if (!el) return;
      var d = i - p, ad = Math.min(Math.abs(d), 1), vis = Math.abs(d) < 0.999;
      el.style.visibility = vis ? "visible" : "hidden";
      el.setAttribute("aria-hidden", vis && ad < 0.5 ? "false" : "true");
      if (!vis) return;
      // Dinlenme hâlinde transform yok: Android'de metin bulanıklığı ve Leaflet ölçüm sapması olmasın.
      el.style.transform = ad < 0.0005 ? "none"
        : "translate3d(" + (d * 100).toFixed(3) + "%,0,0) scale(" + (1 - 0.06 * ad).toFixed(4) + ")";
      el.style.opacity = (1 - 0.45 * ad).toFixed(3);
    });

    var aur = $("aurora"); if (aur) aur.style.setProperty("--pos", p.toFixed(3));

    var nav = $("bottomNav"), blob = $("navBlob");
    var cp = Math.max(0, Math.min(n - 1, p));
    var i0 = Math.floor(cp), i1 = Math.min(n - 1, i0 + 1), f = cp - i0;

    // Renk geçişi: footer vurgusu iki komşu sayfanın rengi arasında akar;
    // ortam ışığı katmanları yalnızca opaklıkla (GPU'da ucuz) çapraz geçer.
    var ca = accentRgb[i0], cb = accentRgb[i1];
    if (nav && ca && cb) {
      nav.style.setProperty("--accent-rgb", [0, 1, 2].map(function (k) {
        return Math.round(ca[k] + (cb[k] - ca[k]) * f);
      }).join(","));
    }
    tints.forEach(function (t, i) { if (t) t.style.opacity = Math.max(0, 1 - Math.abs(i - p)).toFixed(3); });

    if (blob && navCenters.length === n && navCenters[n - 1] > 0) {
      var x = navCenters[i0] + (navCenters[i1] - navCenters[i0]) * f;
      var stretch = Math.sin(Math.PI * f);                    // iki sekme ortasında en uzun
      var w = BLOB_W * (1 + 0.8 * stretch) + Math.min(Math.abs(pager.vel) * 4, 16);
      blob.style.width = w.toFixed(1) + "px";
      blob.style.transform = "translate3d(" + (x - w / 2).toFixed(1) + "px,0,0)";
      var dm = Math.min(Math.abs(cp - MAIN_IDX), 1);         // ana küreye yaklaştıkça erir
      blob.style.opacity = dm.toFixed(3);
      nav.style.setProperty("--main", (1 - dm).toFixed(3));
      nav.style.setProperty("--blobx", x.toFixed(1) + "px");
    }

    var ai = clampIdx(Math.round(p));
    if (ai !== lastActiveIdx) {
      lastActiveIdx = ai;
      navBtns.forEach(function (b, i) { if (b) b.classList.toggle("active", i === ai); });
      updateTopBar();
    }

    // Haritaya yaklaşırken (komşu olunca) önceden kur: kaydırırken boş alan görünmesin.
    if (!mapReady && Math.abs(p - TAB_ORDER.indexOf("tabMap")) < 1) initMap();
  }

  // iOS büyük başlık davranışı: sayfa kayınca üst barda ortada küçük başlık + ince çizgi.
  function updateTopBar() {
    var bar = $("topBar"), page = $(TAB_ORDER[clampIdx(Math.round(pager.pos))]);
    if (!bar || !page) return;
    var mt = $("miniTitle"); if (mt) mt.textContent = page.getAttribute("aria-label") || "";
    bar.classList.toggle("compact", page.scrollTop > COMPACT_AT_PX);
  }

  function stopAnim() {
    if (pager.raf) { cancelAnimationFrame(pager.raf); pager.raf = 0; }
  }

  function animateTo(target, v0) {
    pager.target = clampIdx(target);
    pager.vel = v0 || 0;
    if (pager.raf) return;
    var last = performance.now();
    var step = function (now) {
      var dt = Math.min(0.032, (now - last) / 1000); last = now;
      var a = SPRING_K * (pager.target - pager.pos) - SPRING_C * pager.vel;
      pager.vel += a * dt; pager.pos += pager.vel * dt;
      if (Math.abs(pager.target - pager.pos) < 0.0008 && Math.abs(pager.vel) < 0.02) {
        pager.pos = pager.target; pager.vel = 0; pager.raf = 0;
        renderPager(); settle();
        return;
      }
      renderPager();
      pager.raf = requestAnimationFrame(step);
    };
    pager.raf = requestAnimationFrame(step);
  }

  function jelly(el) {
    if (!el) return;
    el.classList.remove("jelly"); void el.offsetWidth; el.classList.add("jelly");
  }

  // Sayfa tam yerine oturdu: sekmeye özgü yan etkiler yalnızca sekme gerçekten değiştiyse.
  function settle(quiet) {
    var idx = clampIdx(Math.round(pager.pos)), id = TAB_ORDER[idx];
    jelly(idx === MAIN_IDX ? $("navOrb") : document.querySelector("#navBlob i"));
    if (id === pager.cur) return;
    pager.cur = id;
    if (!quiet && navigator.vibrate) { try { navigator.vibrate(8); } catch (e) { /* desteklenmiyor */ } }
    onTabShown(id);
  }

  function showTab(id, instant) {
    var i = TAB_ORDER.indexOf(id); if (i < 0) return;
    if (instant || reducedMotion()) {
      stopAnim(); pager.pos = i; pager.vel = 0;
      renderPager(); settle(instant);   // açılıştaki anlık geçiş titreşmesin
      return;
    }
    animateTo(i, 0);
  }

  function onTabShown(id) {
    if (id === "tabMap") {
      initMap();
      // Harita ilk kez görünür olunca boyutunu yeniden ölç (gri alan/kayma olmasın).
      var remeasure = function () {
        if (!lmap) return;
        lmap.invalidateSize();
        if (meMarker && mapFollow) lmap.setView(meMarker.getLatLng(), Math.max(lmap.getZoom(), 15));
      };
      setTimeout(remeasure, 60);
      setTimeout(remeasure, 300);
      setTimeout(updateMapJob, 200);   // aktif görev varsa hedef + çizgi + navigasyon göster
    }
    if (id === "tabAnnounce") clearAnnounceBadge();
    if (id === "tabMaintenance") { clearMtnBadge(); loadMaintenance(); }
  }

  // Pointer Events: dokunma + fare aynı yoldan. .page'lerde touch-action: pan-y olduğu
  // için dikey kaydırma tarayıcıda kalır (o durumda pointercancel gelir), yatay bize düşer.
  function initPagerGestures() {
    var el = $("pager"); if (!el) return;
    var st = null;

    el.addEventListener("pointerdown", function (e) {
      if (!e.isPrimary || (e.pointerType === "mouse" && e.button !== 0)) return;
      var t = e.target, r = el.getBoundingClientRect();
      var onMap = !!(t.closest && t.closest("#map"));
      var edge = e.clientX - r.left < EDGE_PX || r.right - e.clientX < EDGE_PX;
      if (onMap && !edge) return;                                  // haritayı Leaflet kaydırır
      if (e.pointerType === "mouse" && t.closest && t.closest("input, textarea, audio")) return;
      if (onMap) e.stopPropagation();                              // kenar kaydırması: Leaflet almasın
      stopAnim();                                                  // havadaki sayfayı yakala
      st = { id: e.pointerId, x: e.clientX, y: e.clientY, pos0: pager.pos, w: r.width || 1,
             locked: false, samples: [{ x: e.clientX, t: e.timeStamp }] };
    }, true);

    el.addEventListener("pointermove", function (e) {
      if (!st || e.pointerId !== st.id) return;
      var dx = e.clientX - st.x, dy = e.clientY - st.y;
      if (!st.locked) {
        if (Math.abs(dx) > LOCK_PX && Math.abs(dx) > Math.abs(dy) * 1.2) {
          st.locked = true; st.x = e.clientX; dx = 0;              // eşik sıçraması olmasın
          try { el.setPointerCapture(e.pointerId); } catch (err) { /* yakalama opsiyonel */ }
          el.classList.add("dragging");
        } else if (Math.abs(dy) > LOCK_PX) { release(e); return; } // dikey hareket: kaydırmaya bırak
        else return;
      }
      var max = TAB_ORDER.length - 1, p = st.pos0 - dx / st.w;
      if (p < 0) p *= RUBBER; else if (p > max) p = max + (p - max) * RUBBER;
      st.samples.push({ x: e.clientX, t: e.timeStamp });
      if (st.samples.length > 6) st.samples.shift();
      pager.vel = velocity(st);
      pager.pos = p;
      scheduleRender();
    });

    var release = function (e) {
      if (!st || (e && e.pointerId !== st.id)) return;
      var s = st; st = null;
      el.classList.remove("dragging");
      var start = clampIdx(Math.round(s.pos0));
      if (!s.locked) {                                             // dokundu ama kaydırmadı
        if (pager.pos !== Math.round(pager.pos)) animateTo(Math.round(pager.pos), pager.vel);
        return;
      }
      suppressNextClick();
      var v = velocity(s), target = Math.round(pager.pos);
      if (Math.abs(v) > FLICK_VEL) target = v > 0 ? Math.floor(pager.pos) + 1 : Math.ceil(pager.pos) - 1;
      target = Math.max(start - 1, Math.min(start + 1, target));  // tek hamlede bir sayfa
      animateTo(target, Math.max(-8, Math.min(8, v)));
    };
    el.addEventListener("pointerup", release);
    el.addEventListener("pointercancel", release);
  }

  // Son ~100 ms'deki parmak hızı, sayfa/sn cinsinden (sola kaydırma = pozitif).
  function velocity(s) {
    var a = s.samples[0], b = s.samples[s.samples.length - 1];
    var dt = b.t - a.t;
    if (dt <= 0) return 0;
    return -((b.x - a.x) / dt) * 1000 / s.w;
  }

  // Sürükleme bitince altta kalan butona "tık" gitmesin.
  function suppressNextClick() {
    var h = function (e) { e.stopPropagation(); e.preventDefault(); };
    window.addEventListener("click", h, true);
    setTimeout(function () { window.removeEventListener("click", h, true); }, 60);
  }

  // Butonlara sıvı dokunma dalgası (ripple): basılan noktadan yayılan ışık.
  function initLiquidPress() {
    document.addEventListener("pointerdown", function (e) {
      var b = e.target.closest && e.target.closest("button:not(.navBtn)");
      if (!b || b.disabled) return;
      var r = b.getBoundingClientRect(), size = Math.max(r.width, r.height) * 2.2;
      var rp = document.createElement("span");
      rp.className = "ripple";
      rp.style.width = rp.style.height = size + "px";
      rp.style.left = (e.clientX - r.left - size / 2) + "px";
      rp.style.top = (e.clientY - r.top - size / 2) + "px";
      b.appendChild(rp);
      setTimeout(function () { rp.remove(); }, 700);
    }, { passive: true });
  }

  // ── Gömülü harita (kendi konum + rota izi) ────────────────────────────────
  var MAP_BRAND = "#2ce5c4";   // driver.html --brand ile aynı (Leaflet CSS değişkeni okuyamaz)
  var lmap = null, meMarker = null, trail = null, trailPts = [], mapFollow = true, mapReady = false;
  var jobDestMarker = null, jobDestLine = null;
  function initMap() {
    if (mapReady || typeof L === "undefined") return;
    lmap = L.map("map", { zoomControl: false, attributionControl: false }).setView([41.02, 29.0], 15);
    L.tileLayer("https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png", { maxZoom: 19 }).addTo(lmap);
    trail = L.polyline(trailPts, { color: MAP_BRAND, weight: 4, opacity: .9, lineCap: "round", lineJoin: "round" }).addTo(lmap);
    lmap.on("dragstart", function () { mapFollow = false; });   // kullanıcı gezerken takibi bırak
    var zi = $("mapZoomIn"), zo = $("mapZoomOut");              // büyük +/- zoom butonları (mobil)
    if (zi) zi.onclick = function () { lmap.zoomIn(); };
    if (zo) zo.onclick = function () { lmap.zoomOut(); };
    mapReady = true;
    if (lastFix) placeMe(lastFix.lat, lastFix.lon);
  }
  function meIcon() {
    return L.divIcon({ className: "", iconSize: [18, 18], iconAnchor: [9, 9],
      html: '<div style="width:16px;height:16px;border-radius:50%;background:' + MAP_BRAND + ';border:3px solid #fff;box-shadow:0 0 0 6px rgba(44,229,196,.25),0 2px 6px rgba(0,0,0,.5)"></div>' });
  }
  function placeMe(lat, lon) {
    if (!mapReady) return;
    if (!meMarker) meMarker = L.marker([lat, lon], { icon: meIcon(), zIndexOffset: 1000 }).addTo(lmap);
    else meMarker.setLatLng([lat, lon]);
    if (mapFollow) lmap.panTo([lat, lon], { animate: true, duration: .4 });
  }

  // Görev haritada: hedef işareti (📍) + konumdan hedefe kesikli çizgi + navigasyon butonu.
  // "Harita kısmına tıklandığında hedefe GPS açılsın": hedef işaretine veya butona dokun.
  function openJobNav() {
    if (!curJob) return;
    window.open("https://www.google.com/maps/dir/?api=1&destination=" + curJob.destLat + "," + curJob.destLon, "_blank");
  }
  function updateMapJob() {
    var nb = $("mapNavBtn");
    if (!mapReady || !lmap) return;
    var active = curJob && curJob.status !== "DONE" && curJob.destLat != null;
    if (!active) {
      if (jobDestMarker) { lmap.removeLayer(jobDestMarker); jobDestMarker = null; }
      if (jobDestLine) { lmap.removeLayer(jobDestLine); jobDestLine = null; }
      if (nb) nb.style.display = "none";
      return;
    }
    var dll = [Number(curJob.destLat), Number(curJob.destLon)];
    if (!jobDestMarker) {
      jobDestMarker = L.marker(dll, { icon: L.divIcon({ className: "", iconSize: [30, 30], iconAnchor: [15, 30],
        html: '<span style="font-size:26px;filter:drop-shadow(0 1px 2px #000)">📍</span>' }) }).addTo(lmap);
      jobDestMarker.on("click", openJobNav);
    } else jobDestMarker.setLatLng(dll);
    var me = meMarker ? meMarker.getLatLng() : (lastFix ? L.latLng(lastFix.lat, lastFix.lon) : null);
    if (me) {
      if (!jobDestLine) jobDestLine = L.polyline([me, dll], { color: MAP_BRAND, weight: 3, dashArray: "6 8", opacity: .8 }).addTo(lmap);
      else jobDestLine.setLatLngs([me, dll]);
    }
    if (nb) { nb.style.display = ""; nb.onclick = openJobNav; }
  }
  // "Bugün" mini özeti (mesafe/süre/durak) — iz noktalarından türetilir.
  var tripDistM = 0, tripStartMs = 0, tripStops = 0, stopStartMs = 0, stopCounted = false;
  var STOP_KMH = 3, TRIP_MIN_STOP_MS = 120000;   // hız<3 km/s ve 2 dk → 1 durak

  // onPos'tan beslenir: iz noktası ekle (harita kapalıyken bile birikir), marker'ı taşı.
  function updateMap(lat, lon, speedKmh) {
    var now = Date.now();
    var last = trailPts[trailPts.length - 1];
    if (!last || haversine(last[0], last[1], lat, lon) > 4) {   // >4 m: gürültüyle iz şişmesin
      if (last) tripDistM += haversine(last[0], last[1], lat, lon);
      trailPts.push([lat, lon]);
      if (trailPts.length > 1000) trailPts.shift();
      if (trail) trail.setLatLngs(trailPts);
    }
    if (!tripStartMs) tripStartMs = now;
    if (speedKmh != null && speedKmh <= STOP_KMH) {            // durak tespiti (kesintisiz duruş)
      if (!stopStartMs) stopStartMs = now;
      else if (!stopCounted && now - stopStartMs >= TRIP_MIN_STOP_MS) { tripStops++; stopCounted = true; }
    } else if (speedKmh != null) { stopStartMs = 0; stopCounted = false; }
    placeMe(lat, lon);
    var ms = $("mapSpeed"); if (ms) ms.textContent = speedKmh == null ? "–" : speedKmh;
    updateTripSummary();
    updateMapJob();   // araç ilerledikçe hedefe çizgi ucu takip etsin
  }
  function updateTripSummary() {
    var d = $("tripDist"); if (d) d.textContent = (tripDistM / 1000).toFixed(1);
    var du = $("tripDur"); if (du) du.textContent = fmtDur(tripStartMs ? Date.now() - tripStartMs : 0);
    var s = $("tripStops"); if (s) s.textContent = tripStops;
  }
  function fmtDur(ms) {
    var m = Math.floor(ms / 60000);
    return m < 60 ? m + "dk" : Math.floor(m / 60) + "s " + (m % 60) + "dk";
  }

  // Sürüş bitince özet kartı (mesafe/süre/durak) — sonra sürüş sayaçlarını sıfırlar.
  function showDriveSummary() {
    if (!tripStartMs) return;
    var km = (tripDistM / 1000).toFixed(1), dur = fmtDur(Date.now() - tripStartMs), stops = tripStops;
    var el = document.createElement("div");
    el.id = "driveSummary";
    el.className = "sheetBackdrop";
    el.innerHTML = '<div class="sheet" role="dialog" aria-label="Sürüş özeti">'
      + '<div class="grabber"></div>'
      + '<div class="badge"><svg viewBox="0 0 24 24" fill="currentColor"><path d="M9 16.17 5.53 12.7a1 1 0 0 0-1.41 1.41l4.18 4.18a1 1 0 0 0 1.41 0L20.29 7.71a1 1 0 0 0-1.41-1.41L9 16.17z"/></svg></div>'
      + '<h3>Sürüş tamamlandı</h3><p>İyi sürüşler!</p>'
      + '<div class="stats">'
      + '<div class="stat"><div class="v">' + km + '</div><div class="k">km</div></div>'
      + '<div class="stat"><div class="v">' + dur + '</div><div class="k">süre</div></div>'
      + '<div class="stat"><div class="v">' + stops + '</div><div class="k">durak</div></div>'
      + '</div><button id="driveSummaryClose">Kapat</button></div>';
    document.body.appendChild(el);
    el.querySelector("#driveSummaryClose").onclick = function () { el.remove(); resetTrip(); };
  }
  function resetTrip() {
    tripDistM = 0; tripStartMs = 0; tripStops = 0; stopStartMs = 0; stopCounted = false;
    trailPts.length = 0; if (trail) trail.setLatLngs([]); updateTripSummary();
  }

  // GPS kalite mikro-göstergesi: doğruluğa göre iyi/orta/zayıf.
  function setGpsChip(acc) {
    var chip = $("gpsChip"), txt = $("gpsText");
    if (!chip) return;
    chip.classList.remove("good", "mid", "low");
    if (acc == null) { txt.textContent = "GPS —"; return; }
    var a = Math.round(acc);
    if (a <= 20) { chip.classList.add("good"); txt.textContent = "GPS iyi"; }
    else if (a <= 50) { chip.classList.add("mid"); txt.textContent = "GPS orta ±" + a + "m"; }
    else { chip.classList.add("low"); txt.textContent = "GPS zayıf ±" + a + "m"; }
  }
  function setGpsOff() {
    var chip = $("gpsChip"), txt = $("gpsText");
    if (!chip) return;
    chip.classList.remove("good", "mid"); chip.classList.add("low"); txt.textContent = "GPS yok";
  }

  // ── Admin duyuruları (poll — telefonda JWT yok, /topic yerine anket) ───────
  var BC_POLL_MS = 12000, bcTimer = null, bcPolling = false;
  var BC_SEEN_KEY = "vts_bcast_seen";
  var bcSeen = loadBcSeen();
  var bcPrimed = localStorage.getItem(BC_SEEN_KEY) != null;   // daha önce açıldıysa geçmiş "görülmüş"
  var bcUnread = 0, bcBannerTimer = null;

  function loadBcSeen() { try { return new Set(JSON.parse(localStorage.getItem(BC_SEEN_KEY) || "[]")); } catch (e) { return new Set(); } }
  function saveBcSeen() { try { localStorage.setItem(BC_SEEN_KEY, JSON.stringify(Array.from(bcSeen).slice(-300))); } catch (e) {} }

  function startBroadcasts() { if (bcTimer) clearInterval(bcTimer); pollBroadcasts(); bcTimer = setInterval(pollBroadcasts, BC_POLL_MS); }
  function stopBroadcasts() { if (bcTimer) { clearInterval(bcTimer); bcTimer = null; } hideBcBanner(); }

  function pollBroadcasts() {
    if (!session || !navigator.onLine || bcPolling) return;
    bcPolling = true;
    fetch("/api/v1/track/broadcasts", { headers: { "X-Device-Session": session.sessionToken } })
      .then(function (r) { return r.ok ? r.json() : []; })
      .then(function (list) {
        list = list || [];
        renderAnnounce(list);
        var fresh = list.filter(function (b) { return b.id != null && !bcSeen.has(b.id); });
        list.forEach(function (b) { if (b.id != null) bcSeen.add(b.id); });
        saveBcSeen();
        if (!bcPrimed) { bcPrimed = true; return; }        // ilk yükleme: banner yok (geçmiş)
        fresh.slice().reverse().forEach(onNewBroadcast);   // eskiden yeniye sırayla göster
      })
      .catch(function () {})
      .then(function () { bcPolling = false; });
  }

  function onNewBroadcast(b) {
    if (currentTabId() !== "tabAnnounce") { bcUnread++; updateAnnounceBadge(); }
    showBcBanner(b);
    // Acil duyuruda daha güçlü/uzun titreşim.
    if (navigator.vibrate) navigator.vibrate(b.severity === "URGENT" ? [300, 120, 300, 120, 300] : [120, 60, 120]);
    speak((b.severity === "URGENT" ? "Acil. " : "") + (b.title ? b.title + ". " : "") + (b.body || ""));
  }

  function showBcBanner(b) {
    var el = $("bcastBanner");
    var tt = $("bcastBannerTitle");
    var urgent = b.severity === "URGENT";
    el.classList.toggle("urgent", urgent);
    var lab = el.querySelector(".lab"); if (lab) lab.textContent = urgent ? "Acil duyuru" : "Genel duyuru";
    tt.textContent = b.title || ""; tt.style.display = b.title ? "" : "none";
    $("bcastBannerBody").textContent = b.body || "";
    el.classList.remove("hidden");
    el.onclick = function () { hideBcBanner(); showTab("tabAnnounce"); };
    el.style.top = "-200px"; el.style.opacity = "0";
    requestAnimationFrame(function () { requestAnimationFrame(function () {
      el.style.top = "calc(env(safe-area-inset-top) + 10px)"; el.style.opacity = "1";
    }); });
    if (bcBannerTimer) clearTimeout(bcBannerTimer);
    bcBannerTimer = setTimeout(hideBcBanner, 10000);   // 10 sn ekranda kalır
  }
  function hideBcBanner() {
    var el = $("bcastBanner"); if (!el) return;
    el.style.top = "-200px"; el.style.opacity = "0";
    setTimeout(function () { el.classList.add("hidden"); }, 420);
  }

  function renderAnnounce(list) {
    var box = $("announceList");
    if (!list.length) { box.innerHTML = '<div class="note" style="text-align:left">Henüz duyuru yok.</div>'; return; }
    box.innerHTML = "";
    list.forEach(function (b) {
      var urgent = b.severity === "URGENT";
      var el = document.createElement("div"); el.className = "announce" + (urgent ? " urgent" : "");
      if (b.title || urgent) {
        var t = document.createElement("div"); t.className = "t"; t.textContent = b.title || "";
        if (urgent) { var sv = document.createElement("span"); sv.className = "sev"; sv.textContent = "Acil"; t.appendChild(sv); }
        el.appendChild(t);
      }
      var body = document.createElement("div"); body.textContent = b.body || ""; el.appendChild(body);
      var meta = document.createElement("div"); meta.className = "meta";
      var when = b.at ? new Date(b.at).toLocaleString("tr-TR", { day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit" }) : "";
      meta.textContent = (b.sender || "admin") + (when ? " · " + when : ""); el.appendChild(meta);
      box.appendChild(el);
    });
  }
  function updateAnnounceBadge() {
    var el = $("announceBadge");
    if (bcUnread > 0) { el.textContent = bcUnread > 99 ? "99+" : bcUnread; el.classList.remove("hidden"); }
    else el.classList.add("hidden");
  }
  function clearAnnounceBadge() { bcUnread = 0; updateAnnounceBadge(); }

  // ── Bakım (sürücü işaretler; admin yalnızca görür) ────────────────────────
  var MTN_POLL_MS = 30000, mtnTimer = null, mtnPolling = false, mtnData = [];
  var MTN_LABEL = { PENDING: "Bekleniyor", IN_PROGRESS: "Bakımda", DONE: "Yapıldı" };
  var MTN_STEPS = ["PENDING", "IN_PROGRESS", "DONE"];

  function startMaintenance() { if (mtnTimer) clearInterval(mtnTimer); pollMaintenance(); mtnTimer = setInterval(pollMaintenance, MTN_POLL_MS); }
  function stopMaintenance() { if (mtnTimer) { clearInterval(mtnTimer); mtnTimer = null; } }

  function pollMaintenance() {
    if (!session || !navigator.onLine || mtnPolling) return;
    mtnPolling = true;
    fetch("/api/v1/track/maintenance", { headers: { "X-Device-Session": session.sessionToken } })
      .then(function (r) { return r.ok ? r.json() : []; })
      .then(function (list) {
        mtnData = list || [];
        updateMtnBadge();
        if (currentTabId() === "tabMaintenance") renderMaintenance(mtnData);
      })
      .catch(function () {})
      .then(function () { mtnPolling = false; });
  }

  // Sekmeye girince hızlı yükleme (poll'u beklemeden).
  function loadMaintenance() {
    if (mtnData.length) renderMaintenance(mtnData);
    pollMaintenance();
  }

  function dueNeedingAction() {
    return mtnData.filter(function (m) { return m.due && m.status !== "DONE"; }).length;
  }
  function updateMtnBadge() {
    var el = $("mtnBadge"); if (!el) return;
    var n = dueNeedingAction();
    if (n > 0 && currentTabId() !== "tabMaintenance") {
      el.textContent = n > 99 ? "99+" : n; el.classList.remove("hidden");
    } else el.classList.add("hidden");
  }
  function clearMtnBadge() { var el = $("mtnBadge"); if (el) el.classList.add("hidden"); }

  function renderMaintenance(list) {
    var box = $("mtnList"); if (!box) return;
    if (!list.length) { box.innerHTML = '<div class="note" style="text-align:left">Bu araç için tanımlı bakım yok.</div>'; return; }
    box.innerHTML = "";
    list.forEach(function (m) {
      var card = document.createElement("div");
      card.className = "mtnCard" + (m.due && m.status !== "DONE" ? " due" : "");

      var head = document.createElement("div"); head.className = "h";
      var nm = document.createElement("div"); nm.className = "nm"; nm.textContent = m.name || "Bakım";
      var badge = document.createElement("span");
      badge.className = "mtnBadge " + (m.status || "PENDING");
      badge.textContent = MTN_LABEL[m.status] || "Bekleniyor";
      head.appendChild(nm); head.appendChild(badge); card.appendChild(head);

      var bits = [];
      if (m.nextDueKm != null) bits.push(Number(m.nextDueKm).toLocaleString("tr") + " km");
      if (m.nextDueAt) bits.push(new Date(m.nextDueAt).toLocaleDateString("tr-TR"));
      var sub = document.createElement("div"); sub.className = "sub";
      sub.textContent = (m.due ? "Vadesi geldi · " : "Sonraki: ") + (bits.join(" / ") || "tarih yok");
      card.appendChild(sub);

      var actions = document.createElement("div"); actions.className = "mtnActions";
      MTN_STEPS.forEach(function (st) {
        var b = document.createElement("button");
        b.textContent = MTN_LABEL[st];
        if (m.status === st) b.className = "on";
        b.onclick = function () { setMtnStatus(m.planId, st, b); };
        actions.appendChild(b);
      });
      card.appendChild(actions);
      box.appendChild(card);
    });
  }

  function setMtnStatus(planId, status, btn) {
    if (btn) btn.disabled = true;
    fetch("/api/v1/track/maintenance/" + planId + "/status", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Device-Session": session.sessionToken },
      body: JSON.stringify({ status: status })
    })
      .then(function (r) { if (!r.ok) throw 0; return r.json(); })
      .then(function () {
        if (navigator.vibrate) navigator.vibrate(40);
        pollMaintenance();   // sunucudaki gerçek durumu (DONE sonrası kaydırma dahil) geri al
      })
      .catch(function () { if (btn) btn.disabled = false; });
  }

  // ── Görev (admin atar; sürücü durumu ilerletir) ──────────────────────────
  var JOB_POLL_MS = 20000, jobTimer = null, jobPolling = false, curJob = null;
  var JOB_BADGE = { ASSIGNED: "PENDING", EN_ROUTE: "IN_PROGRESS", ARRIVED: "DONE", DONE: "DONE" };
  var JOB_LABEL = { ASSIGNED: "Atandı", EN_ROUTE: "Yolda", ARRIVED: "Vardı", DONE: "Tamamlandı" };

  function startJob() {
    if (jobTimer) clearInterval(jobTimer);
    var card = $("jobCard");
    if (card) card.querySelectorAll(".mtnActions button").forEach(function (b) {
      b.onclick = function () {
        var st = b.getAttribute("data-jst");
        if (st === "POD") openPodSheet(); else setJobStatus(st, b);
      };
    });
    pollJob();
    jobTimer = setInterval(pollJob, JOB_POLL_MS);
  }
  function stopJob() { if (jobTimer) { clearInterval(jobTimer); jobTimer = null; } }

  function pollJob() {
    if (!session || !navigator.onLine || jobPolling) return;
    jobPolling = true;
    fetch("/api/v1/track/job", { headers: { "X-Device-Session": session.sessionToken } })
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (j) { curJob = (j && j.jobId) ? j : null; renderJob(); })
      .catch(function () {})
      .then(function () { jobPolling = false; });
  }

  function renderJob() {
    var card = $("jobCard"); if (!card) return;
    if (!curJob) { card.classList.add("hidden"); updateMapJob(); return; }
    card.classList.remove("hidden");
    $("jobCardTitle").textContent = curJob.title || "Görev";
    var badge = $("jobCardBadge");
    badge.className = "mtnBadge " + (JOB_BADGE[curJob.status] || "PENDING");
    badge.textContent = JOB_LABEL[curJob.status] || curJob.status;
    var bits = [];
    var total = curJob.stopCount || 1;
    if (total > 1 && curJob.status !== "DONE") bits.push("Durak " + Math.min((curJob.doneCount || 0) + 1, total) + "/" + total);
    if (curJob.destLabel) bits.push(curJob.destLabel);
    if (curJob.remainingKm != null) bits.push(curJob.remainingKm + " km");
    if (curJob.etaMin != null) bits.push("~" + curJob.etaMin + " dk");
    $("jobCardSub").textContent = bits.join(" · ") || "Hedefe git";
    $("jobNavBtn").href = "https://www.google.com/maps/dir/?api=1&destination=" + curJob.destLat + "," + curJob.destLon;
    // Durak şeridi: tamamlanan / şu anki / bekleyen (tek duraklı görevde gizli).
    var rail = $("jobStops"), stops = curJob.stops || [];
    rail.innerHTML = stops.length > 1 ? stops.map(function (st) {
      var cls = st.status === "DONE" || curJob.status === "DONE" ? "done" : (st.stopId === curJob.currentStopId ? "cur" : "");
      return '<i class="' + cls + '" title="' + esc(st.label || ("Durak " + st.seq)) + '"></i>';
    }).join("") : "";
    // Aksiyon butonları: aktif durumu vurgula; görev bittiyse kilitle (kart "Tamamlandı" kalır).
    var finished = curJob.status === "DONE";
    card.querySelectorAll(".mtnActions button").forEach(function (b) {
      var st = b.getAttribute("data-jst");
      b.disabled = finished;
      b.classList.toggle("on", st === curJob.status || (st === "POD" && finished));
    });
    updateMapJob();   // harita sekmesindeki hedef işareti + çizgiyi güncelle
  }

  function setJobStatus(status, btn) {
    if (!curJob) return;
    if (btn) btn.disabled = true;
    fetch("/api/v1/track/job/" + curJob.jobId + "/status", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Device-Session": session.sessionToken },
      body: JSON.stringify({ status: status })
    })
      .then(function (r) { if (!r.ok) throw 0; return r.json(); })
      .then(function () {
        if (navigator.vibrate) navigator.vibrate(40);
        curJob.status = status;   // iyimser: kart kaybolmadan yeni durumu göster
        renderJob();
        pollJob();                // ETA + durak durumunu tazele
      })
      .catch(function () { if (btn) btn.disabled = false; toast("Gönderilemedi, tekrar dene"); });
  }

  // Durak teslim edildi (POD sonrası): son duraksa kart "Tamamlandı" kalır; hemen poll etme
  // (poll boş döner, kart yok olurdu). Değilse sıradaki durağı sunucudan al.
  function onStopCompleted(res) {
    if (navigator.vibrate) navigator.vibrate([40, 60, 40]);
    if (res && res.status === "DONE") {
      curJob.status = "DONE"; curJob.doneCount = curJob.stopCount;
      renderJob(); toast("Görev tamamlandı");
    } else {
      toast("Teslim edildi · sıradaki durağa geç");
      pollJob();
    }
  }

  // ── Sefer öncesi araç kontrolü (DVIR) ─────────────────────────────────────
  var INSP_ITEMS = [["tires", "Lastikler"], ["brakes", "Frenler"], ["lights", "Far & sinyaller"],
    ["fluids", "Sıvı seviyeleri"], ["body", "Kaporta & hasar"], ["horn", "Korna & aynalar"]];
  var inspState = {}, inspBuilt = false, inspTray = null;

  function buildInspection() {
    if (inspBuilt) return;
    var box = $("inspList"); if (!box) return;
    inspBuilt = true;
    box.innerHTML = "";
    INSP_ITEMS.forEach(function (it) {
      var key = it[0];
      inspState[key] = "ok";   // varsayılan: iyi (tek dokunuşla "hepsi iyi" gönderilebilir)
      var row = document.createElement("div"); row.className = "inspRow";
      var nm = document.createElement("div"); nm.className = "nm"; nm.textContent = it[1];
      var btns = document.createElement("div"); btns.className = "inspBtns";
      var ok = document.createElement("button"); ok.textContent = "İyi"; ok.className = "ok";
      var bad = document.createElement("button"); bad.textContent = "Kusurlu";
      ok.onclick = function () { inspState[key] = "ok"; ok.className = "ok"; bad.className = ""; };
      bad.onclick = function () { inspState[key] = "defect"; bad.className = "bad"; ok.className = ""; };
      btns.appendChild(ok); btns.appendChild(bad);
      row.appendChild(nm); row.appendChild(btns); box.appendChild(row);
    });
    var btn = $("inspSubmit"); if (btn) btn.onclick = submitInspection;
    inspTray = photoTray($("inspPhotos"));
    $("inspAddPhoto").onclick = function () { inspTray.pick(); };
  }

  function submitInspection() {
    if (!session) return;
    var btn = $("inspSubmit"), res = $("inspResult");
    btn.disabled = true;
    res.style.color = "var(--label-2)";
    res.textContent = inspTray && inspTray.count() ? "Fotoğraflar yükleniyor…" : "";
    (inspTray ? inspTray.upload("PHOTO") : Promise.resolve([]))
      .then(function (photoIds) {
        return fetch("/api/v1/track/inspection", {
          method: "POST",
          headers: { "Content-Type": "application/json", "X-Device-Session": session.sessionToken },
          body: JSON.stringify({ items: inspState, note: ($("inspNote").value || "").trim(), photoIds: photoIds })
        });
      })
      .then(function (r) { if (!r.ok) throw 0; return r.json(); })
      .then(function (d) {
        if (navigator.vibrate) navigator.vibrate(60);
        res.style.color = d.overall === "DEFECT" ? "var(--danger)" : "var(--teal)";
        res.textContent = d.overall === "DEFECT"
          ? "Kusur bildirildi — merkez bilgilendirildi." : "Kontrol tamam — araç uygun. Teşekkürler.";
        if (d.photos) res.textContent += " (" + d.photos + " fotoğraf)";
        $("inspNote").value = "";
        if (inspTray) inspTray.clear();
      })
      .catch(function () { res.style.color = "var(--danger)"; res.textContent = "Gönderilemedi, tekrar dene."; })
      .then(function () { btn.disabled = false; });
  }

  // ── Faz 1: karne, en yakın akaryakıt, konum paylaşımı ──────────────────────
  // Hepsi sürücünün kendi oturumuyla (X-Device-Session) çalışır; sunucu aracı oturumdan
  // çözer — istemci araç kimliği göndermez, başka aracın verisini isteyemez.
  var SCORE_POLL_MS = 5 * 60 * 1000;               // karne yavaş değişir: 5 dk yeterli
  var SCORE_RING_C = 2 * Math.PI * 26;              // driver.html .scoreCard çemberi r=26
  var TOAST_MS = 2400;
  var scoreTimer = null, scoreData = null, fuelLayer = null, toastTimer = null;
  var VIOLATION_LABEL = {
    SPEED_LIMIT: "Hız aşımı", SUSTAINED_SPEEDING: "Sürekli hız aşımı", HARSH_BRAKING: "Sert fren",
    IDLING: "Uzun rölanti", GEOFENCE_ENTER: "Bölgeye giriş", GEOFENCE_EXIT: "Bölgeden çıkış",
    LOW_FUEL: "Düşük yakıt", LOW_BATTERY: "Düşük batarya"
  };
  var WEEKDAY_TR = ["Paz", "Pzt", "Sal", "Çar", "Per", "Cum", "Cmt"];

  function esc(v) {
    return String(v == null ? "" : v).replace(/[&<>"']/g, function (c) {
      return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c];
    });
  }
  function violationLabel(t) {
    if (VIOLATION_LABEL[t]) return VIOLATION_LABEL[t];
    var s = String(t || "İhlal").replace(/_/g, " ").toLowerCase();
    return s.charAt(0).toUpperCase() + s.slice(1);
  }

  function trackFetch(path, opts) {
    if (!session) return Promise.resolve(null);
    var o = opts || {};
    o.headers = Object.assign({ "X-Device-Session": session.sessionToken }, o.headers || {});
    return fetch(path, o).then(function (r) {
      if (r.status === 401) { sessionLost(); return null; }
      return r.ok ? r.json() : null;
    });
  }

  function toast(msg) {
    var el = $("toast"); if (!el) return;
    el.textContent = msg;
    el.classList.add("show");
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.classList.remove("show"); }, TOAST_MS);
  }

  // Alttan açılan panel: arka plana dokununca veya [data-close] ile kapanır.
  function openSheet(html) {
    var bd = document.createElement("div");
    bd.className = "sheetBackdrop";
    bd.innerHTML = '<div class="sheet" role="dialog"><div class="grabber"></div>' + html + "</div>";
    var close = function () {
      bd.style.transition = "opacity .25s"; bd.style.opacity = "0";
      setTimeout(function () { bd.remove(); }, 250);
    };
    bd.addEventListener("click", function (e) {
      if (e.target === bd || (e.target.closest && e.target.closest("[data-close]"))) close();
    });
    document.body.appendChild(bd);
    return { el: bd, close: close };
  }

  // ── Karne ──
  function startScore() { stopScore(); loadScore(); scoreTimer = setInterval(loadScore, SCORE_POLL_MS); }
  function stopScore() { if (scoreTimer) { clearInterval(scoreTimer); scoreTimer = null; } }
  function loadScore() {
    if (!navigator.onLine) return Promise.resolve(scoreData);
    return trackFetch("/api/v1/track/scorecard")
      .then(function (d) { if (d) { scoreData = d; renderScoreCard(d); } else scoreUnavailable(); return scoreData; })
      .catch(function () { scoreUnavailable(); return scoreData; });
  }
  // Hiç veri alınamadıysa kart "Yükleniyor…"da takılı kalmasın; eski veri varsa o gösterilmeye devam eder.
  function scoreUnavailable() {
    if (scoreData) return;
    var sub = $("scoreSub"); if (sub) sub.textContent = "Şu an alınamadı · dokun, tekrar dene";
  }
  function renderScoreCard(d) {
    var card = $("scoreCard"); if (!card) return;
    card.classList.remove("grade-A", "grade-B", "grade-C", "grade-D");
    card.classList.add("grade-" + d.grade);
    $("scoreNum").textContent = d.score;
    $("scoreRing").style.strokeDasharray = (SCORE_RING_C * d.score / 100).toFixed(1) + " 200";
    $("scoreTitle").textContent = "Karnen · " + d.grade;
    $("scoreSub").textContent = "Filoda " + d.rank + ". / " + d.fleetSize + " · Ortalama " + d.fleetAverage;
  }
  function openScoreSheet() {
    var render = function (d) {
      if (!d) { toast("Karne şu an alınamadı"); return; }
      var max = Math.max(1, Math.max.apply(null, d.trend.map(function (t) { return t.count; })));
      var bars = d.trend.map(function (t, i) {
        var h = Math.round(t.count / max * 100);
        var day = WEEKDAY_TR[new Date(t.day + "T12:00:00").getDay()];
        return '<div class="bar"><i class="' + (t.count ? "hit" : "") + '" style="height:' + Math.max(h, 4) + '%;animation-delay:' + (i * 0.04) + 's" title="' + t.count + '"></i><span>' + day + "</span></div>";
      }).join("");
      var recent = d.recent.length ? '<div class="listGroup">' + d.recent.map(function (v) {
        var when = new Date(v.at).toLocaleString("tr-TR", { day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit" });
        var vals = (v.value != null && v.threshold != null) ? Math.round(v.value) + " / " + Math.round(v.threshold) : "";
        return '<div class="li"><span class="sevDot ' + esc(v.severity) + '"></span><span class="main"><b>' + esc(violationLabel(v.type))
          + "</b><small>" + esc(when) + '</small></span><span class="end">' + esc(vals) + "</span></div>";
      }).join("") + "</div>"
        : '<div class="listGroup"><div class="li"><span class="main"><b>Tebrikler!</b><small>Son dönemde ihlalin yok.</small></span></div></div>';
      openSheet(
        '<div class="badge" style="font:800 30px/1 var(--font-num)">' + esc(d.grade) + "</div>"
        + "<h3>Sürücü karnesi</h3><p>Son " + d.windowDays + " gün</p>"
        + '<div class="stats"><div class="stat"><div class="v">' + d.score + '</div><div class="k">puan</div></div>'
        + '<div class="stat"><div class="v">' + d.rank + "/" + d.fleetSize + '</div><div class="k">sıra</div></div>'
        + '<div class="stat"><div class="v">' + d.fleetAverage + '</div><div class="k">filo ort.</div></div></div>'
        + '<div class="sectionLabel" style="margin-top:20px">Son 7 gün · ihlal</div><div class="bars">' + bars + "</div>"
        + '<div class="sectionLabel" style="margin-top:16px">Son ihlaller</div>' + recent
        + "<button data-close>Kapat</button>");
    };
    if (scoreData) render(scoreData);
    else loadScore().then(render);
  }

  // ── En yakın akaryakıt ──
  function findFuel() {
    if (!lastFix) { toast("Konum bekleniyor…"); return; }
    trackFetch("/api/v1/track/fuel-stations/nearest?lat=" + lastFix.lat.toFixed(5) + "&lon=" + lastFix.lon.toFixed(5))
      .then(function (list) {
        if (!list) { toast("İstasyonlar alınamadı"); return; }
        if (!list.length) { toast("Kayıtlı istasyon bulunamadı"); return; }
        showFuelOnMap(list);
        openSheet('<h3>En yakın akaryakıt</h3><p>Kuş uçuşu mesafeye göre</p><div class="listGroup">'
          + list.map(function (st) {
            var href = "https://www.google.com/maps/dir/?api=1&destination=" + st.lat + "," + st.lon;
            return '<a class="li" href="' + href + '" target="_blank" rel="noopener"><span class="main"><b>' + esc(st.name)
              + "</b><small>" + esc(st.brand || "") + '</small></span><span class="end">' + st.distanceKm.toFixed(1) + " km ›</span></a>";
          }).join("") + '</div><button class="tinted" data-close>Haritada göster</button>');
      })
      .catch(function () { toast("İstasyonlar alınamadı"); });
  }
  function showFuelOnMap(list) {
    if (!mapReady || !lmap) return;
    if (fuelLayer) fuelLayer.clearLayers(); else fuelLayer = L.layerGroup().addTo(lmap);
    var pts = [];
    list.forEach(function (st) {
      var icon = L.divIcon({ className: "", iconSize: [30, 30], iconAnchor: [15, 15],
        html: '<div style="width:30px;height:30px;border-radius:50%;display:grid;place-items:center;background:#ff9f0a;color:#1a1000;border:2px solid #fff;box-shadow:0 3px 10px rgba(0,0,0,.5);font:700 12px/1 -apple-system,Inter,sans-serif">⛽</div>' });
      L.marker([st.lat, st.lon], { icon: icon }).bindTooltip(esc(st.name) + " · " + st.distanceKm.toFixed(1) + " km").addTo(fuelLayer);
      pts.push([st.lat, st.lon]);
    });
    if (lastFix) pts.push([lastFix.lat, lastFix.lon]);
    mapFollow = false;   // kullanıcı istasyonlara bakıyor; konum takibi haritayı geri çekmesin
    lmap.fitBounds(pts, { padding: [60, 60], maxZoom: 16 });
  }

  // ── Konum paylaşımı ──
  function shareLocation() {
    var btn = $("shareBtn"); if (btn) btn.disabled = true;
    trackFetch("/api/v1/track/share", { method: "POST" })
      .then(function (d) {
        if (!d) { toast("Link oluşturulamadı"); return; }
        var url = location.origin + d.path;
        var until = new Date(d.expiresAt).toLocaleString("tr-TR", { day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit" });
        var sh = openSheet('<h3>Canlı konum linki</h3><p>' + esc(until) + " tarihine kadar geçerli</p>"
          + '<div class="shareUrl">' + esc(url) + "</div>"
          + '<div class="sheetActions">'
          + (navigator.share ? '<button id="shareNative">Paylaş</button>' : "")
          + '<button class="tinted" id="shareCopy">Kopyala</button></div>'
          + '<button class="ghost" data-close style="margin-top:10px">Kapat</button>');
        var c = sh.el.querySelector("#shareCopy");
        if (c) c.onclick = function () { copyText(url).then(function (ok) { toast(ok ? "Link kopyalandı" : "Kopyalanamadı — linki elle seç"); }); };
        var n = sh.el.querySelector("#shareNative");
        if (n) n.onclick = function () {
          navigator.share({ title: "FleetFlow canlı konum", text: "Aracımın canlı konumu", url: url }).catch(function () { /* kullanıcı vazgeçti */ });
        };
      })
      .catch(function () { toast("Link oluşturulamadı"); })
      .then(function () { if (btn) btn.disabled = false; });
  }
  // Panoya kopyala: güvenli bağlamda Clipboard API, değilse (ör. LAN üzerinden http) eski yöntem.
  function copyText(text) {
    if (navigator.clipboard && window.isSecureContext) {
      return navigator.clipboard.writeText(text).then(function () { return true; }, function () { return legacyCopy(text); });
    }
    return Promise.resolve(legacyCopy(text));
  }
  function legacyCopy(text) {
    var ta = document.createElement("textarea");
    ta.value = text; ta.setAttribute("readonly", ""); ta.style.position = "fixed"; ta.style.opacity = "0";
    document.body.appendChild(ta); ta.select();
    var ok = false;
    try { ok = document.execCommand("copy"); } catch (e) { ok = false; }
    ta.remove();
    return ok;
  }

  $("scoreCard").onclick = openScoreSheet;
  $("shareBtn").onclick = shareLocation;
  $("fuelBtn").onclick = function () { showTab("tabMap"); setTimeout(findFuel, 450); };   // sayfa oturunca
  $("mapFuelBtn").onclick = findFuel;

  // ── Biyometrik hızlı giriş (yalnızca APK/IPA içinde) ───────────────────────
  // Plaka+şifre, cihazın donanım kasasında (Android Keystore / iOS Keychain) biyometriye
  // BAĞLI bir anahtarla şifrelenmiş saklanır (accessControl = BIOMETRY_CURRENT_SET):
  // her okuma canlı bir parmak izi/yüz doğrulaması ister; parmak izi/yüz kaydı değişirse
  // anahtar geçersizleşir. JS tarafında yalnızca "hangi plaka için açık" bilgisi tutulur.
  var BIO_SERVER = "fleetflow.driver";              // kasadaki kayıt anahtarı
  var BIO_PLATE_KEY = "vts_bio_plate";              // hassas değil: yalnızca plaka
  var BIO_DECLINED_KEY = "vts_bio_declined";
  var BIO_ACCESS_CURRENT_SET = 1;                   // AccessControl.BIOMETRY_CURRENT_SET
  var BIO_CANCEL_CODES = ["11", "15", "16", "17"];  // APP/SYSTEM/USER_CANCEL, USER_FALLBACK
  var BIO_TYPE_LABEL = { 1: "Touch ID", 2: "Face ID", 3: "Parmak izi", 4: "Yüz tanıma" };
  var bioInfo = null;                               // isAvailable() sonucu (önbellek)

  function bioPlugin() {
    if (!inCapacitor()) return null;
    var C = window.Capacitor;
    if (C.Plugins && C.Plugins.NativeBiometric) return C.Plugins.NativeBiometric;
    return C.registerPlugin ? C.registerPlugin("NativeBiometric") : null;
  }
  function bioAvailable() {
    var B = bioPlugin(); if (!B) return Promise.resolve(null);
    if (bioInfo) return Promise.resolve(bioInfo);
    return B.isAvailable({ useFallback: false })
      .then(function (r) { bioInfo = r && r.isAvailable ? r : null; return bioInfo; })
      .catch(function () { return null; });
  }
  function bioName() { return (bioInfo && BIO_TYPE_LABEL[bioInfo.biometryType]) || "Biyometrik doğrulama"; }
  function bioCancelled(e) { return !!e && BIO_CANCEL_CODES.indexOf(String(e.code)) >= 0; }

  // Giriş ekranı: hızlı giriş açıksa butonu göster; autoPrompt ise doğrudan sor.
  function initBioLogin(autoPrompt) {
    var btn = $("bioBtn"), off = $("bioOff");
    var plate = localStorage.getItem(BIO_PLATE_KEY);
    btn.classList.add("hidden"); off.classList.add("hidden");
    if (!plate) return;
    bioAvailable().then(function (info) {
      if (!info) return;                             // donanım yok / kayıt silinmiş
      $("bioLabel").textContent = bioName() + " ile giriş";
      btn.classList.remove("hidden"); off.classList.remove("hidden");
      if (autoPrompt && !$("loginView").classList.contains("hidden")) bioLogin();
    });
  }

  function bioLogin() {
    var B = bioPlugin(); if (!B) return;
    B.getSecureCredentials({ server: BIO_SERVER, title: "FleetFlow'a giriş", subtitle: "Araca hızlı giriş",
      negativeButtonText: "Şifreyle gir", reason: "Araca giriş yap" })
      .then(function (c) {
        if (!c || !c.username || !c.password) { disableBio(); return; }
        $("plate").value = c.username;
        $("password").value = c.password;
        doLogin(true);
      })
      .catch(function (e) {
        if (bioCancelled(e)) return;                 // sürücü vazgeçti: şifre formu açık kalır
        disableBio();                                // anahtar geçersiz (ör. yeni parmak izi) → yeniden kurulmalı
        $("loginErr").textContent = "Hızlı giriş kullanılamıyor — şifrenle gir, sonra yeniden aç.";
      });
  }

  function offerBioEnroll(plate, password) {
    if (localStorage.getItem(BIO_PLATE_KEY) === plate || localStorage.getItem(BIO_DECLINED_KEY) === plate) return;
    bioAvailable().then(function (info) {
      if (!info) return;
      var sh = openSheet('<div class="badge">' + FINGERPRINT_SVG + "</div>"
        + "<h3>" + esc(bioName()) + " ile hızlı giriş</h3>"
        + "<p>Bir dahaki sefere şifre yazmadan " + esc(plate) + " aracına giriş yap. Şifren yalnızca bu telefonun güvenli kasasında saklanır.</p>"
        + '<button id="bioEnable">Etkinleştir</button>'
        + '<button class="ghost" id="bioLater" style="margin-top:10px">Şimdi değil</button>');
      sh.el.querySelector("#bioLater").onclick = function () {
        localStorage.setItem(BIO_DECLINED_KEY, plate);   // aynı plaka için tekrar sorma
        password = null;                                 // kapanıştaki şifre referansını bırak
        sh.close();
      };
      sh.el.querySelector("#bioEnable").onclick = function () {
        bioPlugin().setCredentials({ username: plate, password: password, server: BIO_SERVER,
          accessControl: BIO_ACCESS_CURRENT_SET, title: "Hızlı girişi etkinleştir", negativeButtonText: "Vazgeç" })
          .then(function () {
            localStorage.setItem(BIO_PLATE_KEY, plate);
            localStorage.removeItem(BIO_DECLINED_KEY);
            password = null;
            sh.close(); toast(bioName() + " ile hızlı giriş açıldı");
          })
          .catch(function (e) { if (!bioCancelled(e)) toast("Hızlı giriş açılamadı"); });   // tekrar denenebilir
      };
    });
  }

  function disableBio() {
    localStorage.removeItem(BIO_PLATE_KEY);
    var B = bioPlugin();
    if (B) B.deleteCredentials({ server: BIO_SERVER }).catch(function () { /* zaten yok */ });
    $("bioBtn").classList.add("hidden"); $("bioOff").classList.add("hidden");
  }

  var FINGERPRINT_SVG = '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M17.81 4.47c-.08 0-.16-.02-.23-.06C15.66 3.42 14 3 12.01 3c-1.98 0-3.86.47-5.57 1.41-.24.13-.54.04-.68-.2a.506.506 0 0 1 .2-.68C7.82 2.52 9.86 2 12.01 2c2.13 0 3.99.47 6.03 1.52.25.13.34.43.21.67a.49.49 0 0 1-.44.28zM3.5 9.72a.499.499 0 0 1-.41-.79c.99-1.4 2.25-2.5 3.75-3.27C9.98 4.04 14 4.03 17.15 5.65c1.5.77 2.76 1.86 3.75 3.25a.5.5 0 0 1-.12.7c-.23.16-.54.11-.7-.12a9.388 9.388 0 0 0-3.39-2.94c-2.87-1.47-6.54-1.47-9.4.01-1.36.7-2.5 1.7-3.4 2.96-.08.14-.23.21-.39.21zm6.25 12.07a.47.47 0 0 1-.35-.15c-.87-.87-1.34-1.43-2.01-2.64-.69-1.23-1.05-2.73-1.05-4.34 0-2.97 2.54-5.39 5.66-5.39s5.66 2.42 5.66 5.39c0 .28-.22.5-.5.5s-.5-.22-.5-.5c0-2.42-2.09-4.39-4.66-4.39-2.57 0-4.66 1.97-4.66 4.39 0 1.44.32 2.77.93 3.85.64 1.15 1.08 1.64 1.85 2.42.19.2.19.51 0 .71-.11.1-.24.15-.37.15zm7.17-1.85c-1.19 0-2.24-.3-3.1-.89-1.49-1.01-2.38-2.65-2.38-4.39 0-.28.22-.5.5-.5s.5.22.5.5c0 1.41.72 2.74 1.94 3.56.71.48 1.54.71 2.54.71.24 0 .64-.03 1.04-.1.27-.05.53.13.58.41.05.27-.13.53-.41.58-.57.11-1.07.12-1.21.12zM14.91 22c-.04 0-.09-.01-.13-.02-1.59-.44-2.63-1.03-3.72-2.1a7.297 7.297 0 0 1-2.17-5.22c0-1.62 1.38-2.94 3.08-2.94 1.7 0 3.08 1.32 3.08 2.94 0 1.07.93 1.94 2.08 1.94s2.08-.87 2.08-1.94c0-3.77-3.25-6.83-7.25-6.83-2.84 0-5.44 1.58-6.61 4.03-.39.81-.59 1.76-.59 2.8 0 .78.07 2.01.67 3.61.1.26-.03.55-.29.64-.26.1-.55-.04-.64-.29a11.14 11.14 0 0 1-.73-3.96c0-1.2.23-2.29.68-3.24 1.33-2.79 4.28-4.6 7.51-4.6 4.55 0 8.25 3.51 8.25 7.83 0 1.62-1.38 2.94-3.08 2.94s-3.08-1.32-3.08-2.94c0-1.07-.93-1.94-2.08-1.94s-2.08.87-2.08 1.94c0 1.71.66 3.31 1.87 4.51.95.94 1.86 1.46 3.27 1.85.27.07.42.35.35.61-.05.23-.26.38-.47.38z"/></svg>';

  $("bioBtn").onclick = bioLogin;
  $("bioOff").onclick = function () { disableBio(); toast("Hızlı giriş kapatıldı"); };

  // ── Faz 2: fotoğraf, teslimat kanıtı (POD), görev geçmişi ─────────────────
  // Fotoğraflar telefonda küçültülüp (≤1600 px JPEG) tek tek yüklenir; sunucu photoId döner ve
  // kayıt (kontrol / durak) gönderilirken bu id'lerle bağlanır. İçerik türünü sunucu baytlardan
  // doğrular; istemci yalnızca kolaylık için küçültür.
  var PHOTO_MAX_PX = 1600, PHOTO_QUALITY = 0.8, PHOTO_MAX_PER_TRAY = 5;   // + imza = sunucu sınırı (6)
  var pickResolver = null;

  function pickPhotoFile() {
    var inp = $("photoPick");
    return new Promise(function (resolve) {
      pickResolver = resolve;
      inp.value = "";
      inp.click();
    });
  }
  $("photoPick").addEventListener("change", function (e) {
    var f = e.target.files && e.target.files[0];
    if (pickResolver) { pickResolver(f || null); pickResolver = null; }
  });

  // Görüntüyü en uzun kenarı PHOTO_MAX_PX olacak şekilde küçültüp JPEG Blob'a çevirir.
  function shrinkImage(file) {
    return new Promise(function (resolve, reject) {
      var url = URL.createObjectURL(file), img = new Image();
      img.onload = function () {
        var k = Math.min(1, PHOTO_MAX_PX / Math.max(img.naturalWidth, img.naturalHeight));
        var c = document.createElement("canvas");
        c.width = Math.round(img.naturalWidth * k); c.height = Math.round(img.naturalHeight * k);
        c.getContext("2d").drawImage(img, 0, 0, c.width, c.height);
        URL.revokeObjectURL(url);
        c.toBlob(function (b) { b ? resolve(b) : reject(new Error("encode")); }, "image/jpeg", PHOTO_QUALITY);
      };
      img.onerror = function () { URL.revokeObjectURL(url); reject(new Error("decode")); };
      img.src = url;
    });
  }

  function uploadPhoto(blob, kind) {
    var fd = new FormData();
    fd.append("file", blob, kind === "SIGNATURE" ? "signature.png" : "photo.jpg");
    fd.append("kind", kind);
    return fetch("/api/v1/track/photos", { method: "POST", headers: { "X-Device-Session": session.sessionToken }, body: fd })
      .then(function (r) {
        if (r.status === 401) { sessionLost(); throw new Error("session"); }
        if (r.status === 429) throw new Error("Çok fazla fotoğraf yüklendi, biraz sonra tekrar dene.");
        if (!r.ok) throw new Error("Fotoğraf yüklenemedi.");
        return r.json();
      })
      .then(function (d) { return d.photoId; });
  }

  // Küçük resim kutusu: seç → önizle → kaldır; upload() sırayla yükleyip id'leri döner.
  function photoTray(box) {
    var items = [];
    function render() {
      box.innerHTML = "";
      items.forEach(function (it, i) {
        var th = document.createElement("div"); th.className = "th";
        var im = document.createElement("img"); im.src = it.url; im.alt = "Fotoğraf " + (i + 1);
        var rm = document.createElement("button"); rm.type = "button"; rm.textContent = "×"; rm.setAttribute("aria-label", "Fotoğrafı kaldır");
        rm.onclick = function () { URL.revokeObjectURL(it.url); items.splice(i, 1); render(); };
        th.appendChild(im); th.appendChild(rm); box.appendChild(th);
      });
    }
    return {
      count: function () { return items.length; },
      pick: function () {
        if (items.length >= PHOTO_MAX_PER_TRAY) { toast("En fazla " + PHOTO_MAX_PER_TRAY + " fotoğraf"); return; }
        pickPhotoFile().then(function (f) {
          if (!f) return;
          return shrinkImage(f).then(function (b) { items.push({ blob: b, url: URL.createObjectURL(b) }); render(); });
        }).catch(function () { toast("Fotoğraf açılamadı"); });
      },
      upload: function (kind) {
        var ids = [];
        return items.reduce(function (p, it) {
          return p.then(function () { return uploadPhoto(it.blob, kind).then(function (id) { ids.push(id); }); });
        }, Promise.resolve()).then(function () { return ids; });
      },
      clear: function () { items.forEach(function (it) { URL.revokeObjectURL(it.url); }); items = []; render(); }
    };
  }

  // İmza alanı: parmakla çizim; signed() boş mu söyler, toBlob() PNG verir.
  function signaturePad(canvas) {
    var ctx, drawing = false, signed = false, last = null;
    function fit() {
      var r = canvas.getBoundingClientRect(), dpr = window.devicePixelRatio || 1;
      canvas.width = Math.round(r.width * dpr); canvas.height = Math.round(r.height * dpr);
      ctx = canvas.getContext("2d");
      ctx.scale(dpr, dpr);
      ctx.lineWidth = 2.4; ctx.lineCap = "round"; ctx.lineJoin = "round"; ctx.strokeStyle = "#111";
    }
    function pt(e) { var r = canvas.getBoundingClientRect(); return { x: e.clientX - r.left, y: e.clientY - r.top }; }
    canvas.addEventListener("pointerdown", function (e) {
      drawing = true; last = pt(e); canvas.setPointerCapture(e.pointerId);
      ctx.beginPath(); ctx.arc(last.x, last.y, 1.2, 0, Math.PI * 2); ctx.fillStyle = "#111"; ctx.fill();
      signed = true;
    });
    canvas.addEventListener("pointermove", function (e) {
      if (!drawing) return;
      var p = pt(e);
      ctx.beginPath(); ctx.moveTo(last.x, last.y); ctx.lineTo(p.x, p.y); ctx.stroke();
      last = p;
    });
    ["pointerup", "pointercancel"].forEach(function (t) { canvas.addEventListener(t, function () { drawing = false; }); });
    fit();
    return {
      signed: function () { return signed; },
      clear: function () { ctx.clearRect(0, 0, canvas.width, canvas.height); signed = false; },
      toBlob: function () { return new Promise(function (res) { canvas.toBlob(res, "image/png"); }); }
    };
  }

  // Teslimat kanıtı: alıcı adı, not, fotoğraf(lar) ve imza — hepsi opsiyonel; şu anki durağı kapatır.
  function openPodSheet() {
    if (!curJob || !curJob.currentStopId || curJob.status === "DONE") return;
    var total = curJob.stopCount || 1, n = Math.min((curJob.doneCount || 0) + 1, total);
    var sh = openSheet(
      "<h3>Teslimat kanıtı</h3>"
      + "<p>" + esc(curJob.destLabel || "Durak") + (total > 1 ? " · Durak " + n + "/" + total : "") + "</p>"
      + '<label class="field"><span>Teslim alan</span><input id="podRecipient" maxlength="120" placeholder="Ad Soyad (opsiyonel)" autocomplete="off"></label>'
      + '<label class="field"><span>Not</span><input id="podNote" maxlength="500" placeholder="Örn. kapıya bırakıldı (opsiyonel)"></label>'
      + '<div class="field"><span>Fotoğraf</span><div class="photoTray" id="podPhotos"></div>'
      + '<button type="button" class="tinted addPhoto" id="podAddPhoto" style="margin-top:0">Fotoğraf çek</button></div>'
      + '<div class="field"><span>İmza</span><canvas class="sigPad" id="podSig"></canvas>'
      + '<div class="sigBar"><span>Parmağınla imzala</span><button type="button" id="podSigClear">Temizle</button></div></div>'
      + '<div class="sheetActions"><button id="podSubmit">Teslim et</button>'
      + '<button class="ghost" data-close>Vazgeç</button></div>'
      + '<div class="note" id="podErr" style="color:var(--red);margin-top:8px"></div>');
    var q = function (sel) { return sh.el.querySelector(sel); };
    var tray = photoTray(q("#podPhotos"));
    var pad = signaturePad(q("#podSig"));
    q("#podAddPhoto").onclick = function () { tray.pick(); };
    q("#podSigClear").onclick = function () { pad.clear(); };
    var jobId = curJob.jobId, stopId = curJob.currentStopId;
    q("#podSubmit").onclick = function () {
      var btn = this; btn.disabled = true; btn.textContent = "Gönderiliyor…"; q("#podErr").textContent = "";
      tray.upload("PHOTO")
        .then(function (ids) {
          if (!pad.signed()) return ids;
          return pad.toBlob().then(function (b) { return uploadPhoto(b, "SIGNATURE"); })
            .then(function (sid) { return ids.concat([sid]); });
        })
        .then(function (ids) {
          return fetch("/api/v1/track/job/" + jobId + "/stops/" + stopId + "/complete", {
            method: "POST",
            headers: { "Content-Type": "application/json", "X-Device-Session": session.sessionToken },
            body: JSON.stringify({ recipient: q("#podRecipient").value, note: q("#podNote").value, photoIds: ids })
          });
        })
        .then(function (r) {
          if (r.status === 409 || r.status === 404) { sh.close(); toast("Görev güncellendi"); pollJob(); return null; }
          if (!r.ok) throw new Error("Teslim gönderilemedi.");
          return r.json();
        })
        .then(function (d) { if (!d) return; tray.clear(); sh.close(); onStopCompleted(d); })
        .catch(function (e) {
          btn.disabled = false; btn.textContent = "Teslim et";
          q("#podErr").textContent = (e && e.message && e.message !== "session") ? e.message : "Gönderilemedi, tekrar dene.";
        });
    };
  }

  function openJobHistory() {
    trackFetch("/api/v1/track/jobs/history").then(function (list) {
      if (!list) { toast("Geçmiş alınamadı"); return; }
      var body = list.length ? '<div class="listGroup">' + list.map(function (j) {
        var when = j.completedAt ? new Date(j.completedAt).toLocaleString("tr-TR", { day: "2-digit", month: "short", hour: "2-digit", minute: "2-digit" }) : "";
        var ok = j.status === "DONE";
        return '<div class="li"><div class="main"><b>' + esc(j.title || "Görev") + "</b>"
          + "<small>" + esc(when) + " · " + j.doneCount + "/" + j.stopCount + " durak</small></div>"
          + '<span class="mtnBadge ' + (ok ? "DONE" : "CANCELLED") + '">' + (ok ? "Tamamlandı" : "İptal") + "</span></div>";
      }).join("") + "</div>" : '<p>Henüz tamamlanan görev yok.</p>';
      openSheet("<h3>Görev geçmişi</h3><p>Son " + list.length + " görev</p>" + body
        + '<div class="sheetActions"><button class="ghost" data-close>Kapat</button></div>');
    }).catch(function () { toast("Geçmiş alınamadı"); });
  }
  $("histBtn").onclick = openJobHistory;

  // ── PWA service worker ────────────────────────────────────────────────────
  if ("serviceWorker" in navigator) {
    navigator.serviceWorker.register("/sw.js").catch(function () {});
  }

  initLiquidPress();
  updateNetMetric();
  window.addEventListener("online", updateNetMetric);
  window.addEventListener("offline", updateNetMetric);
  resume();   // tüm modül değişkenleri atandıktan sonra (bkz. resume() açıklaması)
  initBioLogin(true);   // giriş ekranı açıksa hızlı girişi bir kez otomatik sor
})();
