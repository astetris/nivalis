(function () {
  if (window.__NIVALIS_BRIDGE_LOADED__) {
    if (typeof window.__NIVALIS_RESCAN__ === "function") {
      window.__NIVALIS_RESCAN__();
    }
    return;
  }
  window.__NIVALIS_BRIDGE_LOADED__ = true;

  const seenUrls = new Set();

  // 広告・計測系ドメインを検知対象から除外
  const AD_HOST_PATTERNS = [
    "unityads.unity3d.com",
    "doubleclick.net",
    "googlesyndication.com",
    "googleadservices.com",
    "adservice.google.",
    "adsrvr.org",
    "adnxs.com",
    "taboola.com",
    "outbrain.com",
    "criteo.com",
    "applovin.com",
    "ironsrc.com"
  ];

  function isAdUrl(url) {
    const lower = url.toLowerCase();
    return AD_HOST_PATTERNS.some((p) => lower.includes(p));
  }

  function extractExtension(rawUrl) {
    if (!rawUrl || typeof rawUrl !== "string") return "";
    try {
      const clean = rawUrl.split("#")[0].split("?")[0];
      const lastDot = clean.lastIndexOf(".");
      if (lastDot === -1) return "";
      const ext = clean.substring(lastDot + 1).toLowerCase();
      return ext.length <= 5 ? ext : "";
    } catch (_) {
      return "";
    }
  }

  function guessMimeType(ext) {
    switch (ext) {
      case "mp4": return "video/mp4";
      case "webm": return "video/webm";
      case "m3u8": return "application/x-mpegURL";
      case "mp3": return "audio/mpeg";
      case "m4a": return "audio/mp4";
      case "aac": return "audio/aac";
      case "ogg": return "audio/ogg";
      case "wav": return "audio/wav";
      default: return "";
    }
  }

  function toAbsoluteUrl(url) {
    if (!url || typeof url !== "string") return "";
    const trimmed = url.trim();
    if (!trimmed || trimmed.startsWith("data:") || trimmed.startsWith("javascript:") || trimmed.startsWith("blob:")) {
      return "";
    }
    try {
      return new URL(trimmed, window.location.href).href;
    } catch (_) {
      return "";
    }
  }

  function notifyMedia(rawUrl, meta) {
    const absUrl = toAbsoluteUrl(rawUrl);
    if (!absUrl || !(absUrl.startsWith("http://") || absUrl.startsWith("https://"))) return;
    if (isAdUrl(absUrl)) return;

    const ext = extractExtension(absUrl);
    if (ext === "ts" || ext === "m4s") return;

    const mime = ((meta && meta.mimeType) || guessMimeType(ext) || "").toLowerCase();
    const supportedExt = ["mp4", "webm", "m3u8", "mp3", "m4a", "aac", "ogg", "wav"].includes(ext);
    const isMediaMime = mime.startsWith("video/") || mime.startsWith("audio/") || mime.includes("mpegurl");
    if (!supportedExt && !isMediaMime) return;

    if (seenUrls.has(absUrl)) return;
    seenUrls.add(absUrl);

    const durationSec = (meta && Number.isFinite(meta.duration) && meta.duration > 0)
      ? Math.round(meta.duration)
      : -1;

    const payload = JSON.stringify({
      url: absUrl,
      ext: ext,
      mimeType: mime,
      durationSec: durationSec,
      title: document.title || "",
      pageUrl: window.location.href
    });

    try {
      if (window.NivalisBridge && typeof window.NivalisBridge.onMediaDetected === "function") {
        window.NivalisBridge.onMediaDetected(payload);
      } else if (window.NivalisBridge && typeof window.NivalisBridge.onMediaFound === "function") {
        window.NivalisBridge.onMediaFound(absUrl, document.title || "nivalis_media", window.location.href);
      }
    } catch (_) {}
  }

  function attachMediaElement(el) {
    if (!el) return;
    const report = () => {
      const duration = el.duration;
      if (el.currentSrc) notifyMedia(el.currentSrc, { duration });
      if (el.src) notifyMedia(el.src, { duration });
      el.querySelectorAll("source").forEach((s) => {
        if (s.src) notifyMedia(s.src, { duration, mimeType: s.type || "" });
      });
    };

    if (!el.__nivalisHooked__) {
      el.__nivalisHooked__ = true;
      ["loadedmetadata", "canplay", "playing", "loadeddata"].forEach((evt) => {
        el.addEventListener(evt, report, { passive: true });
      });
    }
    report();
  }

  function scanDom() {
    try {
      document.querySelectorAll("video, audio").forEach(attachMediaElement);
      document.querySelectorAll("source").forEach((s) => {
        if (s.src) notifyMedia(s.src, { mimeType: s.type || "" });
      });
    } catch (_) {}
  }

  window.__NIVALIS_RESCAN__ = function () {
    scanDom();
  };

  try {
    const observer = new MutationObserver(() => scanDom());
    if (document.documentElement) {
      observer.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ["src"] });
    }
  } catch (_) {}

  document.addEventListener("DOMContentLoaded", scanDom);
  scanDom();

  const origFetch = window.fetch;
  if (typeof origFetch === "function") {
    window.fetch = function (...args) {
      const reqUrl = typeof args[0] === "string" ? args[0] : (args[0] && args[0].url);
      if (reqUrl) notifyMedia(reqUrl, {});
      return origFetch.apply(this, args).then((res) => {
        try {
          const ct = (res.headers && res.headers.get("content-type")) || "";
          notifyMedia(res.url || reqUrl, { mimeType: ct });
        } catch (_) {}
        return res;
      });
    };
  }

  const origOpen = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (method, url, ...rest) {
    this.__nivalisUrl__ = url;
    if (url) notifyMedia(url, {});
    if (!this.__nivalisLoadBound__) {
      this.__nivalisLoadBound__ = true;
      this.addEventListener("load", function () {
        try {
          const ct = this.getResponseHeader("content-type") || "";
          notifyMedia(this.responseURL || this.__nivalisUrl__, { mimeType: ct });
        } catch (_) {}
      }, { passive: true });
    }
    return origOpen.call(this, method, url, ...rest);
  };
})();
