const NATIVE_APP = "hscookies";

let port = null;
let prepareInFlight = false;
let registeredFpScript = null;

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function errorText(error) {
  return error && error.message ? error.message : String(error);
}

async function log(message) {
  try {
    if (port) {
      port.postMessage({ type: "log", message: String(message) });
      return;
    }
  } catch (e) {}
  try {
    await browser.runtime.sendNativeMessage(NATIVE_APP, { type: "log", message: String(message) });
  } catch (e) {}
}

function hostFromCookie(cookie, fallbackUrl) {
  const domain = String(cookie.domain || "").replace(/^\./, "");
  if (domain) return domain;
  const candidateUrl = cookie.url || fallbackUrl;
  if (!candidateUrl) return "";
  try {
    return new URL(candidateUrl).hostname;
  } catch (e) {
    return "";
  }
}

function sameSite(value) {
  const clean = String(value || "").toLowerCase();
  if (clean === "strict") return "strict";
  if (clean === "lax") return "lax";
  if (clean === "none" || clean === "no_restriction") return "no_restriction";
  return undefined;
}

function safeContextIds(contextId) {
  const bytes = new TextEncoder().encode(String(contextId || ""));
  let hex = "";
  bytes.forEach((byte) => {
    hex += byte.toString(16).padStart(2, "0");
  });
  const trimmed = hex.replace(/^0+/, "") || "0";
  return Array.from(new Set(["gvctx" + hex, "gvctx" + trimmed]));
}

function candidateStoreIds(contextId) {
  const candidates = [];
  for (const safeId of safeContextIds(contextId)) {
    candidates.push("firefox-container-" + safeId);
    candidates.push(safeId);
  }
  if (contextId) {
    candidates.push("firefox-container-" + contextId);
    candidates.push(String(contextId));
  }
  return Array.from(new Set(candidates));
}

async function findStoreIds(contextId) {
  const candidates = candidateStoreIds(contextId);
  await log("Candidate store IDs: " + candidates.join(", "));
  const found = [];
  const fallbackStores = [];

  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const tabs = await browser.tabs.query({});
      if (tabs.length > 0 || attempt === 1) {
        await log("tabs.query attempt=" + (attempt + 1) + " count=" + tabs.length + " storeIds=" + tabs.map((tab) => tab.cookieStoreId || "").join(", "));
        for (const tab of tabs) {
          if (tab.cookieStoreId && candidates.includes(tab.cookieStoreId)) found.push(tab.cookieStoreId);
        }
        for (const tab of tabs) {
          if (tab.cookieStoreId && tab.cookieStoreId !== "firefox-default" && tab.cookieStoreId !== "firefox-private") {
            found.push(tab.cookieStoreId);
          }
        }
        break;
      }
    } catch (e) {
      await log("tabs.query failed: " + errorText(e));
      break;
    }
    await sleep(200);
  }

  try {
    const stores = await browser.cookies.getAllCookieStores();
    await log("getAllCookieStores returned: " + stores.map((store) => store.id + "(" + (store.tabIds || []).length + ")").join(", "));
    for (const store of stores) {
      if (store.id && candidates.includes(store.id)) found.push(store.id);
    }
    for (const store of stores) {
      if (!store.id || store.id === "firefox-default" || store.id === "firefox-private") continue;
      if (store.tabIds && store.tabIds.length) {
        found.push(store.id);
      } else {
        fallbackStores.push(store.id);
      }
    }
  } catch (e) {
    await log("getAllCookieStores failed: " + errorText(e));
  }

  const result = Array.from(new Set([...found, ...candidates, ...fallbackStores]));
  await log("Final store IDs to try: " + result.join(", "));
  return result;
}

function cookieDetails(cookie, fallbackUrl) {
  if (!cookie || !cookie.name) return null;
  const host = hostFromCookie(cookie, fallbackUrl);
  if (!host) return null;
  const path = cookie.path || "/";
  const secure = !!cookie.secure;
  const scheme = host === "localhost" || host === "127.0.0.1" ? "http" : "https";
  const details = {
    url: scheme + "://" + host + path,
    name: String(cookie.name),
    value: cookie.value == null ? "" : String(cookie.value),
    path,
    secure,
    httpOnly: !!cookie.httpOnly,
  };
  if (cookie.domain && String(cookie.domain).startsWith(".")) {
    details.domain = host;
  }
  const ss = sameSite(cookie.sameSite);
  if (ss) details.sameSite = ss;
  const expires = Number(cookie.expires != null ? cookie.expires : cookie.expirationDate);
  if (Number.isFinite(expires) && expires > 0) {
    if (expires * 1000 < Date.now()) return null;
    details.expirationDate = expires;
  }
  return details;
}

async function setCookieWithStore(cookie, storeId, fallbackUrl) {
  const base = cookieDetails(cookie, fallbackUrl);
  if (!base) return { ok: false, error: "invalid cookie details" };
  const attempts = [];
  const withStore = { ...base };
  if (storeId) withStore.storeId = storeId;
  attempts.push(withStore);
  const withoutDomain = { ...withStore };
  delete withoutDomain.domain;
  attempts.push(withoutDomain);
  const withoutSameSite = { ...withoutDomain };
  delete withoutSameSite.sameSite;
  attempts.push(withoutSameSite);
  let lastError = "";
  for (let i = 0; i < attempts.length; i++) {
    try {
      await browser.cookies.set(attempts[i]);
      return { ok: true, attempt: i + 1 };
    } catch (e) {
      lastError = errorText(e);
    }
  }
  return { ok: false, error: lastError };
}

async function applyCookies(cookies, contextId, startUrl) {
  await log("applyCookies start total=" + (cookies || []).length + " contextId=" + contextId);
  const list = (cookies || []).filter((cookie) => cookieDetails(cookie, startUrl));
  await log("Valid cookie details count=" + list.length + " skipped=" + ((cookies || []).length - list.length));
  if (!list.length) return { count: 0, storeId: "", error: "" };

  const storeIds = await findStoreIds(contextId);
  let workingStore = null;
  let probedCookieIndex = -1;
  let applied = 0;
  let lastError = "";

  const probeLimit = Math.min(5, list.length);
  for (const storeId of storeIds) {
    for (let idx = 0; idx < probeLimit; idx++) {
      const candidate = list[idx];
      await log("Probing storeId=" + storeId + " idx=" + idx + " cookie=" + candidate.name + "@" + hostFromCookie(candidate, startUrl));
      const result = await setCookieWithStore(candidate, storeId, startUrl);
      if (result.ok) {
        workingStore = storeId;
        probedCookieIndex = idx;
        applied = 1;
        await log("Probe succeeded storeId=" + storeId + " idx=" + idx + " attempt=" + result.attempt);
        break;
      }
      lastError = result.error || "";
      await log("Probe failed storeId=" + storeId + " idx=" + idx + " error=" + lastError);
    }
    if (workingStore) break;
  }

  if (!workingStore) {
    await log("No working cookie store found");
    return { count: 0, storeId: "", error: lastError };
  }

  const rest = list.filter((_, idx) => idx !== probedCookieIndex);
  for (let i = 0; i < rest.length; i += 25) {
    const batch = rest.slice(i, i + 25);
    const results = await Promise.all(batch.map((cookie) => setCookieWithStore(cookie, workingStore, startUrl)));
    const ok = results.filter((result) => result.ok).length;
    const failed = results.length - ok;
    const firstError = (results.find((result) => !result.ok) || {}).error || "";
    applied += ok;
    await log("Batch " + (Math.floor(i / 25) + 1) + " done ok=" + ok + " failed=" + failed + " appliedSoFar=" + applied + (firstError ? " firstError=" + firstError : ""));
  }
  await log("applyCookies finished applied=" + applied + " validTotal=" + list.length + " storeId=" + workingStore);
  return { count: applied, storeId: workingStore, error: "" };
}

function buildPageSpoofFnBody(cfgLiteral) {
  return `(function(cfg){
    try {
      if (window.__hsFpDone) return;
      window.__hsFpDone = true;

      var hashSeed = 2166136261;
      var seedStr = String(cfg.seed || cfg.userAgent || "hsbrowser");
      for (var s = 0; s < seedStr.length; s++) {
        hashSeed ^= seedStr.charCodeAt(s);
        hashSeed = Math.imul(hashSeed, 16777619);
      }
      function nextUnit() {
        hashSeed ^= hashSeed << 13;
        hashSeed ^= hashSeed >>> 17;
        hashSeed ^= hashSeed << 5;
        return ((hashSeed >>> 0) % 10000) / 10000;
      }

      function defGetter(target, prop, value) {
        if (!target) return;
        try {
          Object.defineProperty(target, prop, {
            get: function() { return value; },
            configurable: true
          });
        } catch (e) {}
      }

      var navProto = typeof Navigator !== "undefined" ? Navigator.prototype : navigator;
      if (cfg.language) {
        defGetter(navProto, "language", cfg.language);
      }
      if (Array.isArray(cfg.languages) && cfg.languages.length) {
        var langs = cfg.languages.slice();
        defGetter(navProto, "languages", langs);
      }
      if (cfg.platform) defGetter(navProto, "platform", cfg.platform);
      if (cfg.vendor) defGetter(navProto, "vendor", cfg.vendor);
      if (cfg.cpuCores > 0) defGetter(navProto, "hardwareConcurrency", cfg.cpuCores);
      if (cfg.deviceMemory > 0 && /Chrome|Edg|CriOS/i.test(cfg.userAgent || "")) {
        defGetter(navProto, "deviceMemory", cfg.deviceMemory);
      }
      if (cfg.doNotTrack === "1" || cfg.doNotTrack === "0") {
        defGetter(navProto, "doNotTrack", cfg.doNotTrack);
      } else if (cfg.doNotTrack === "null") {
        defGetter(navProto, "doNotTrack", null);
      }

      if (cfg.screenWidth > 0 && cfg.screenHeight > 0 && typeof Screen !== "undefined") {
        defGetter(Screen.prototype, "width", cfg.screenWidth);
        defGetter(Screen.prototype, "height", cfg.screenHeight);
        defGetter(Screen.prototype, "availWidth", cfg.screenWidth);
        defGetter(Screen.prototype, "availHeight", Math.max(0, cfg.screenHeight - 40));
        defGetter(Screen.prototype, "colorDepth", 24);
        defGetter(Screen.prototype, "pixelDepth", 24);
        if (cfg.pixelRatio > 0) defGetter(window, "devicePixelRatio", cfg.pixelRatio);
      }

      if (cfg.timezone && typeof Intl !== "undefined" && Intl.DateTimeFormat) {
        var tz = cfg.timezone;
        var OrigDTF = Intl.DateTimeFormat;
        var origGetOffset = Date.prototype.getTimezoneOffset;
        var origToString = Date.prototype.toString;
        var origToTimeString = Date.prototype.toTimeString;
        var origLocaleString = Date.prototype.toLocaleString;
        var origLocaleDate = Date.prototype.toLocaleDateString;
        var origLocaleTime = Date.prototype.toLocaleTimeString;

        function computeOffsetMinutes(ms) {
          try {
            var parts = new OrigDTF("en-US", {
              timeZone: tz,
              year: "numeric", month: "2-digit", day: "2-digit",
              hour: "2-digit", minute: "2-digit", second: "2-digit",
              hour12: false
            }).formatToParts(new Date(ms));
            var map = {};
            for (var i = 0; i < parts.length; i++) map[parts[i].type] = parts[i].value;
            var h = Number(map.hour === "24" ? "0" : map.hour);
            var utcWall = Date.UTC(Number(map.year), Number(map.month) - 1, Number(map.day), h, Number(map.minute), Number(map.second));
            return Math.round((ms - utcWall) / 60000);
          } catch (e) {
            return origGetOffset.call(new Date(ms));
          }
        }

        function withTz(options) {
          var copy = options ? Object.assign({}, options) : {};
          if (!copy.timeZone) copy.timeZone = tz;
          return copy;
        }

        function DateTimeFormatProxy(locales, options) {
          return new OrigDTF(locales, withTz(options));
        }
        DateTimeFormatProxy.prototype = OrigDTF.prototype;
        DateTimeFormatProxy.supportedLocalesOf = OrigDTF.supportedLocalesOf;
        Intl.DateTimeFormat = DateTimeFormatProxy;

        Date.prototype.getTimezoneOffset = function() {
          var ms = this.getTime();
          if (isNaN(ms)) return NaN;
          return computeOffsetMinutes(ms);
        };
        Date.prototype.toLocaleString = function(locales, options) {
          return origLocaleString.call(this, locales, withTz(options));
        };
        Date.prototype.toLocaleDateString = function(locales, options) {
          return origLocaleDate.call(this, locales, withTz(options));
        };
        Date.prototype.toLocaleTimeString = function(locales, options) {
          return origLocaleTime.call(this, locales, withTz(options));
        };
        Date.prototype.toTimeString = function() {
          try {
            return new OrigDTF("en-US", { timeZone: tz, hour12: false, hour: "2-digit", minute: "2-digit", second: "2-digit", timeZoneName: "long" }).format(this);
          } catch (e) {
            return origToTimeString.call(this);
          }
        };
        Date.prototype.toString = function() {
          try {
            return new OrigDTF("en-US", { timeZone: tz, weekday: "short", month: "short", day: "2-digit", year: "numeric", hour12: false, hour: "2-digit", minute: "2-digit", second: "2-digit", timeZoneName: "short" }).format(this);
          } catch (e) {
            return origToString.call(this);
          }
        };
      }

      if (cfg.geoEnabled && typeof cfg.geoLat === "number" && typeof cfg.geoLng === "number" && navigator.geolocation) {
        var makePos = function() {
          return {
            coords: {
              latitude: cfg.geoLat,
              longitude: cfg.geoLng,
              accuracy: cfg.geoAccuracy || 30,
              altitude: null,
              altitudeAccuracy: null,
              heading: null,
              speed: null
            },
            timestamp: Date.now()
          };
        };
        navigator.geolocation.getCurrentPosition = function(success) {
          if (typeof success === "function") setTimeout(function() { success(makePos()); }, 15);
        };
        navigator.geolocation.watchPosition = function(success) {
          if (typeof success === "function") setTimeout(function() { success(makePos()); }, 15);
          return 1;
        };
      }

      if (cfg.webrtcMode === "disable") {
        try {
          window.RTCPeerConnection = undefined;
          window.webkitRTCPeerConnection = undefined;
          window.mozRTCPeerConnection = undefined;
        } catch (e) {}
      }

      if (cfg.canvasNoise && typeof HTMLCanvasElement !== "undefined") {
        var shift = Math.floor(nextUnit() * 3) + 1;
        var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
        var origToBlob = HTMLCanvasElement.prototype.toBlob;
        var origGetImageData = typeof CanvasRenderingContext2D !== "undefined" ? CanvasRenderingContext2D.prototype.getImageData : null;

        function noisyCopy(canvas) {
          try {
            var w = canvas.width, h = canvas.height;
            if (!w || !h || w * h > 4000000) return canvas;
            var copy = document.createElement("canvas");
            copy.width = w;
            copy.height = h;
            var ctx = copy.getContext("2d");
            if (!ctx) return canvas;
            ctx.drawImage(canvas, 0, 0);
            var img = ctx.getImageData(0, 0, Math.min(w, 8), Math.min(h, 8));
            if (img && img.data && img.data.length >= 4) {
              img.data[0] = (img.data[0] ^ shift) & 255;
              ctx.putImageData(img, 0, 0);
            }
            return copy;
          } catch (e) {
            return canvas;
          }
        }

        HTMLCanvasElement.prototype.toDataURL = function() {
          return origToDataURL.apply(noisyCopy(this), arguments);
        };
        if (origToBlob) {
          HTMLCanvasElement.prototype.toBlob = function() {
            return origToBlob.apply(noisyCopy(this), arguments);
          };
        }
        if (origGetImageData) {
          CanvasRenderingContext2D.prototype.getImageData = function() {
            var data = origGetImageData.apply(this, arguments);
            try {
              if (data && data.data && data.data.length >= 4) data.data[0] = (data.data[0] ^ shift) & 255;
            } catch (e) {}
            return data;
          };
        }
      }

      if (cfg.audioNoise) {
        var delta = (nextUnit() - 0.5) * 0.0001;
        if (typeof AudioBuffer !== "undefined" && AudioBuffer.prototype.getChannelData) {
          var noisyBuffers = typeof WeakSet !== "undefined" ? new WeakSet() : null;
          var origGetChannelData = AudioBuffer.prototype.getChannelData;
          AudioBuffer.prototype.getChannelData = function() {
            var arr = origGetChannelData.apply(this, arguments);
            try {
              if (arr && arr.length > 0 && (!noisyBuffers || !noisyBuffers.has(this))) {
                if (noisyBuffers) noisyBuffers.add(this);
                arr[0] += delta;
              }
            } catch (e) {}
            return arr;
          };
        }
        if (typeof AnalyserNode !== "undefined" && AnalyserNode.prototype.getFloatFrequencyData) {
          var origGetFloat = AnalyserNode.prototype.getFloatFrequencyData;
          AnalyserNode.prototype.getFloatFrequencyData = function(array) {
            origGetFloat.call(this, array);
            if (array && array.length) {
              for (var i = 0; i < array.length; i += 17) array[i] += 0.0001;
            }
          };
        }
      }
    } catch (err) {}
  })(${cfgLiteral});`;
}

function buildContentScriptCode(fingerprint) {
  const cfgLiteral = JSON.stringify(fingerprint || {});
  const pagePayload = buildPageSpoofFnBody(cfgLiteral);
  return `(function(){
    var cfg = ${cfgLiteral};
    try {
      var code = ${JSON.stringify(pagePayload)};
      var parent = document.head || document.documentElement;
      if (parent) {
        var s = document.createElement("script");
        s.textContent = code;
        parent.appendChild(s);
        s.remove();
      }
    } catch (e) {}
    try {
      if (typeof window.wrappedJSObject !== "undefined" && !window.wrappedJSObject.__hsFpDone && typeof exportFunction === "function" && typeof cloneInto === "function") {
        var w = window.wrappedJSObject;
        w.__hsFpDone = true;
        function defX(target, prop, val) {
          if (!target) return;
          try {
            var clonedVal = (val && typeof val === "object") ? cloneInto(val, w) : val;
            var desc = cloneInto({ get: exportFunction(function() { return clonedVal; }, w), configurable: true }, w, { cloneFunctions: true });
            w.Object.defineProperty(target, prop, desc);
          } catch (err) {}
        }
        var navProto = w.Navigator ? w.Navigator.prototype : w.navigator;
        if (cfg.language) defX(navProto, "language", cfg.language);
        if (Array.isArray(cfg.languages) && cfg.languages.length) defX(navProto, "languages", cfg.languages);
        if (cfg.platform) defX(navProto, "platform", cfg.platform);
        if (cfg.vendor) defX(navProto, "vendor", cfg.vendor);
        if (cfg.cpuCores > 0) defX(navProto, "hardwareConcurrency", cfg.cpuCores);
        if (cfg.deviceMemory > 0 && /Chrome|Edg|CriOS/i.test(cfg.userAgent || "")) defX(navProto, "deviceMemory", cfg.deviceMemory);
        if (cfg.doNotTrack === "1" || cfg.doNotTrack === "0") defX(navProto, "doNotTrack", cfg.doNotTrack);
        else if (cfg.doNotTrack === "null") defX(navProto, "doNotTrack", null);
        if (cfg.webrtcMode === "disable") {
          try { w.RTCPeerConnection = undefined; w.webkitRTCPeerConnection = undefined; w.mozRTCPeerConnection = undefined; } catch (err) {}
        }
        if (cfg.geoEnabled && typeof cfg.geoLat === "number" && typeof cfg.geoLng === "number" && w.navigator && w.navigator.geolocation) {
          var makePos = function() {
            return cloneInto({
              coords: { latitude: cfg.geoLat, longitude: cfg.geoLng, accuracy: cfg.geoAccuracy || 30, altitude: null, altitudeAccuracy: null, heading: null, speed: null },
              timestamp: Date.now()
            }, w);
          };
          w.navigator.geolocation.getCurrentPosition = exportFunction(function(ok) { if (typeof ok === "function") setTimeout(function() { ok(makePos()); }, 15); }, w);
          w.navigator.geolocation.watchPosition = exportFunction(function(ok) { if (typeof ok === "function") setTimeout(function() { ok(makePos()); }, 15); return 1; }, w);
        }
      }
    } catch (e) {}
  })();`;
}

async function registerFingerprintScript(fingerprint) {
  if (!browser.contentScripts || !browser.contentScripts.register) {
    await log("browser.contentScripts.register unavailable");
    return false;
  }
  if (registeredFpScript && typeof registeredFpScript.unregister === "function") {
    try {
      await registeredFpScript.unregister();
    } catch (e) {}
    registeredFpScript = null;
  }
  const code = buildContentScriptCode(fingerprint);
  registeredFpScript = await browser.contentScripts.register({
    matches: ["<all_urls>"],
    js: [{ code }],
    runAt: "document_start",
    allFrames: true,
    matchAboutBlank: false,
  });
  await log("Fingerprint document_start script registered");
  return true;
}

function parseCookies(message) {
  if (!message) return [];
  if (Array.isArray(message.cookies)) return message.cookies;
  if (typeof message.cookiesJson === "string") {
    try {
      const parsed = JSON.parse(message.cookiesJson);
      return Array.isArray(parsed) ? parsed : [];
    } catch (e) {
      return [];
    }
  }
  return [];
}

let sessionReceived = false;

async function replyHost(payload) {
  try {
    if (port) {
      port.postMessage(payload);
      return;
    }
  } catch (e) {}
  try {
    await browser.runtime.sendNativeMessage(NATIVE_APP, payload);
  } catch (e) {}
}

async function handleMessage(message) {
  if (!message) return;
  if (message.type !== "prepareSession" && message.type !== "applyCookies") return;
  if (prepareInFlight) {
    await log("prepareSession ignored: already running");
    return;
  }
  sessionReceived = true;
  prepareInFlight = true;
  try {
    let fpRegistered = false;
    if (message.fingerprint) {
      try {
        fpRegistered = await registerFingerprintScript(message.fingerprint);
      } catch (fpErr) {
        await log("Fingerprint registration failed: " + errorText(fpErr));
      }
    }

    const cookies = parseCookies(message);
    await log("prepareSession cookies=" + cookies.length + " contextId=" + (message.contextId || "") + " fpRegistered=" + fpRegistered);
    let result = { count: 0, storeId: "", error: "" };
    if (cookies.length > 0) {
      result = await applyCookies(cookies, message.contextId || "", message.startUrl || "");
    }
    const payload = {
      type: message.type === "prepareSession" ? "sessionReady" : "cookiesDone",
      count: result.count,
      total: cookies.length,
      storeId: result.storeId,
      fpRegistered,
      error: result.error,
    };
    await log("Sending " + payload.type + " count=" + payload.count + "/" + payload.total + " fp=" + fpRegistered);
    await replyHost(payload);
  } catch (e) {
    await log("prepareSession failed: " + errorText(e));
    await replyHost({
      type: message.type === "prepareSession" ? "sessionReady" : "cookiesDone",
      count: 0,
      total: 0,
      storeId: "",
      fpRegistered: false,
      error: errorText(e),
    });
  } finally {
    prepareInFlight = false;
  }
}

async function pollNativeSession() {
  if (sessionReceived || prepareInFlight) return;
  try {
    await log("Trying sendNativeMessage getSession fallback");
    const reply = await browser.runtime.sendNativeMessage(NATIVE_APP, { type: "getSession" });
    if (reply && (reply.type === "prepareSession" || reply.type === "applyCookies")) {
      await handleMessage(reply);
      return;
    }
  } catch (e) {
    console.warn("hscookies getSession failed:", errorText(e));
  }
  if (!sessionReceived) {
    setTimeout(pollNativeSession, 1200);
  }
}

function connect() {
  try {
    port = browser.runtime.connectNative(NATIVE_APP);
    port.onMessage.addListener(handleMessage);
    port.onDisconnect.addListener(() => {
      port = null;
      prepareInFlight = false;
      setTimeout(connect, 800);
    });
    port.postMessage({ type: "ready" });
  } catch (e) {
    console.warn("hscookies connectNative failed:", errorText(e));
    port = null;
    setTimeout(connect, 800);
  }
}

connect();
setTimeout(pollNativeSession, 1200);
