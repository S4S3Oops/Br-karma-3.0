(function () {
  "use strict";

  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

  const LIKE_WORDS = [
    "like", "unlike", "j'aime", "je n'aime plus", "me gusta", "ya no me gusta",
    "gefällt mir", "gefällt mir nicht mehr", "curtir", "descurtir", "mi piace",
    "suka", "batal suka", "좋아요", "좋아요 취소", "いいね", "いいねを取り消す",
    "赞", "取消赞", "पसंद", "पसंद नहीं", "أعجبني", "إلغاء الإعجاب", "beğen", "beğenmekten vazgeç"
  ];

  const UNLIKE_WORDS = [
    "unlike", "je n'aime plus", "ya no me gusta", "gefällt mir nicht mehr",
    "descurtir", "batal suka", "좋아요 취소", "いいねを取り消す", "取消赞",
    "إلغاء الإعجاب", "beğenmekten vazgeç"
  ];

  const FOLLOW_WORDS = [
    "follow", "follow back", "suivre", "seguir", "folgen", "segui", "ikuti",
    "팔로우", "フォロー", "关注", "फ़ॉलो", "متابعة", "takip et"
  ];

  const FOLLOWING_WORDS = [
    "following", "requested", "unfollow", "abonné", "siguiendo", "solicitado",
    "abonniert", "seguindo", "seguiti", "mengikuti", "diminta", "팔로잉", "요청됨",
    "フォロー中", "リクエスト済み", "已关注", "متابَع", "takip ediliyor"
  ];

  let activeCfg = window.__PR_ORDER_CFG__ || {
    orderId: "",
    igUsername: "",
    targetUrl: "",
    action: "auto",
    upperMaxY: 640,
    waitMs: 24000,
    confirmMs: 10000
  };

  function sendResult(status, reason, extra = {}) {
    const payloadObj = {
      order_id: activeCfg.orderId,
      ig_username: activeCfg.igUsername,
      action: activeCfg.action,
      target_url: activeCfg.targetUrl,
      final_url: location.href,
      status,
      reason,
      completed_at: Date.now(),
      ...extra
    };
    const payload = JSON.stringify(payloadObj);
    try {
      if (window.AndroidBridge && typeof window.AndroidBridge.onOrderCompleted === "function") {
        window.AndroidBridge.onOrderCompleted(payload);
      }
    } catch (_) {}
    try {
      if (window.WorkerBridge && typeof window.WorkerBridge.onOrderDone === "function") {
        window.WorkerBridge.onOrderDone(String(activeCfg.orderId || ""), String(status), String(reason));
      }
    } catch (_) {}
  }

  function isVisible(el) {
    if (!el) return false;
    const r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    const cs = getComputedStyle(el);
    return cs.display !== "none" && cs.visibility !== "hidden" && parseFloat(cs.opacity) > 0;
  }

  function realClick(el) {
    const t = el.closest("button,a,[role='button']") || el;
    try { t.scrollIntoView({ block: "center", inline: "nearest" }); } catch (_) {}
    ["pointerdown", "mousedown", "mouseup"].forEach((ev) => {
      try { t.dispatchEvent(new MouseEvent(ev, { bubbles: true, cancelable: true })); } catch (_) {}
    });
    try { HTMLElement.prototype.click.call(t); } catch (_) { t.click(); }
  }

  function matchesAny(str, list) {
    const s = (str || "").trim().toLowerCase();
    if (!s) return false;
    return list.some((w) => s === w || s.startsWith(w + " ") || s.includes(w));
  }

  function hasUnavailableError() {
    const txt = ((document.body && (document.body.innerText || document.body.textContent)) || "").toLowerCase();
    return (
      txt.includes("sorry, this page isn't available") ||
      txt.includes("page may have been removed") ||
      txt.includes("link you followed may be broken") ||
      txt.includes("esta página no está disponible") ||
      txt.includes("cette page n'est pas disponible") ||
      txt.includes("هذه الصفحة غير متوفرة")
    );
  }

  function findFollowBtn() {
    const maxY = Number(activeCfg.upperMaxY || 640);
    const list = Array.from(document.querySelectorAll("button,[role='button']"))
      .filter((el) => {
        if (!isVisible(el)) return false;
        const r = el.getBoundingClientRect();
        return r.top >= 0 && r.top <= maxY;
      })
      .sort((a, b) => (a.tagName === "BUTTON" ? -1 : 1) - (b.tagName === "BUTTON" ? -1 : 1));

    for (const el of list) {
      const txt = (el.innerText || el.textContent || "").trim().toLowerCase();
      const aria = (el.getAttribute("aria-label") || "").trim().toLowerCase();
      if (matchesAny(txt, FOLLOWING_WORDS) || matchesAny(aria, FOLLOWING_WORDS)) continue;
      if (txt === "follow" || txt === "follow back" || matchesAny(txt, FOLLOW_WORDS) || matchesAny(aria, FOLLOW_WORDS)) {
        return el;
      }
    }
    return null;
  }

  function isFollowConfirmed() {
    const maxY = Number(activeCfg.upperMaxY || 640);
    return Array.from(document.querySelectorAll("button,[role='button']")).some((el) => {
      if (!isVisible(el)) return false;
      const r = el.getBoundingClientRect();
      if (r.top < 0 || r.top > maxY) return false;
      const txt = (el.innerText || el.textContent || "").trim().toLowerCase();
      const aria = (el.getAttribute("aria-label") || "").trim().toLowerCase();
      return matchesAny(txt, FOLLOWING_WORDS) || matchesAny(aria, FOLLOWING_WORDS);
    });
  }

  function hasLoginWall() {
    const txt = ((document.body && (document.body.innerText || document.body.textContent)) || "").toLowerCase();
    if (/\/accounts\/login/i.test(location.href)) return true;
    return txt.includes("log in") && txt.includes("sign up") && !findFollowBtn();
  }

  function detectMode() {
    const m = String(activeCfg.action || "auto").toLowerCase();
    if (m === "follow" || m === "like" || m === "follow_and_like") return m;
    if (/instagram\.com\/(p|reel|reels|tv)\//i.test(location.href) || /\/(p|reel|reels|tv)\//i.test(activeCfg.targetUrl || "")) {
      return "like";
    }
    return "follow";
  }

  function findLikeBtn() {
    const candidates = Array.from(document.querySelectorAll("svg[aria-label], [role='button'], button"));
    for (const el of candidates) {
      const aria = (el.getAttribute("aria-label") || "").trim().toLowerCase();
      const txt = (el.textContent || "").trim().toLowerCase();
      if (matchesAny(aria, UNLIKE_WORDS) || txt === "unlike" || matchesAny(txt, UNLIKE_WORDS)) {
        return { alreadyLiked: true, el: null };
      }
      if (matchesAny(aria, LIKE_WORDS) || txt === "like" || matchesAny(txt, LIKE_WORDS)) {
        const btn = el.closest("button,[role='button']") || el;
        if (isVisible(btn)) return { alreadyLiked: false, el: btn };
      }
    }

    const svgs = Array.from(document.querySelectorAll("svg"));
    for (const svg of svgs) {
      const btn = svg.closest("button,[role='button']") || svg;
      if (!isVisible(btn)) continue;
      const r = btn.getBoundingClientRect();
      if (r.width < 24 || r.width > 64 || r.height < 24 || r.height > 64) continue;
      const paths = Array.from(svg.querySelectorAll("path"));
      const fill = ((paths[0] && paths[0].getAttribute("fill")) || svg.getAttribute("fill") || "").toLowerCase();
      const d = (paths[0] && paths[0].getAttribute("d")) || "";
      if (d.length > 20 && (fill.includes("ed4956") || fill.includes("ff3040") || fill.includes("rgb(255, 48, 64)"))) {
        return { alreadyLiked: true, el: null };
      }
      if (d.length > 20 && r.left < window.innerWidth * 0.45) {
        return { alreadyLiked: false, el: btn };
      }
    }

    return { alreadyLiked: false, el: null };
  }

  async function doFollow() {
    if (/instagram\.com\/(p|reel|reels|tv)\//i.test(location.href)) {
      return { ok: false, status: "skipped", reason: "post_url_not_profile" };
    }
    const waitMs = Number(activeCfg.waitMs || 24000);
    const confirmMs = Number(activeCfg.confirmMs || 10000);
    const t0 = Date.now();
    let clicked = false;
    while (Date.now() - t0 < waitMs) {
      if (hasUnavailableError()) return { ok: false, status: "skipped", reason: "page_unavailable" };
      if (isFollowConfirmed()) return { ok: true, status: "completed", reason: "following_confirmed" };
      if (hasLoginWall()) return { ok: false, status: "failed", reason: "login_wall" };
      const btn = findFollowBtn();
      if (btn) {
        realClick(btn);
        clicked = true;
        const c0 = Date.now();
        while (Date.now() - c0 < confirmMs) {
          if (isFollowConfirmed()) return { ok: true, status: "completed", reason: "clicked_and_confirmed" };
          await sleep(600);
        }
      }
      await sleep(900);
    }
    return { ok: false, status: clicked ? "unconfirmed" : "failed", reason: clicked ? "clicked_follow" : "no_follow_btn" };
  }

  async function doLike() {
    const waitMs = Number(activeCfg.waitMs || 24000);
    const t0 = Date.now();
    let scrolled = false;
    while (Date.now() - t0 < waitMs) {
      if (hasUnavailableError()) return { ok: false, status: "skipped", reason: "page_unavailable" };
      const found = findLikeBtn();
      if (found.alreadyLiked) return { ok: true, status: "completed", reason: "already_liked" };
      if (found.el) {
        realClick(found.el);
        await sleep(1400);
        if (findLikeBtn().alreadyLiked) return { ok: true, status: "completed", reason: "like_confirmed" };
      } else if (!scrolled && Date.now() - t0 > 3500) {
        scrolled = true;
        try { window.scrollBy({ top: Math.round(window.innerHeight * 0.75), behavior: "smooth" }); } catch (_) {}
      }
      await sleep(800);
    }
    return { ok: false, status: "failed", reason: "no_like_btn" };
  }

  async function run() {
    const orderId = String(activeCfg.orderId || "");
    if (window.__prOrderRunning && window.__prActiveOrderId === orderId) return;
    window.__prActiveOrderId = orderId;
    window.__prOrderRunning = true;

    try {
      await sleep(900);
      if (hasUnavailableError()) {
        sendResult("skipped", "page_unavailable");
        return;
      }

      const mode = detectMode();
      if (mode === "like") {
        const r = await doLike();
        sendResult(r.status, r.reason);
        return;
      }
      if (mode === "follow_and_like") {
        const f = await doFollow();
        if (!f.ok) return sendResult(f.status, f.reason);
        const l = await doLike();
        return sendResult(l.ok ? "completed" : l.status, `${f.reason}+${l.reason}`);
      }
      const f = await doFollow();
      sendResult(f.status, f.reason);
    } finally {
      window.__prOrderRunning = false;
    }
  }

  window.__prStartOrder = function (cfg) {
    activeCfg = { ...activeCfg, ...(cfg || {}) };
    window.__PR_ORDER_CFG__ = activeCfg;
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", () => setTimeout(run, 900), { once: true });
    } else {
      setTimeout(run, 900);
    }
  };

  if (!window.__prWorkerInjected || (activeCfg.orderId && window.__prActiveOrderId !== String(activeCfg.orderId))) {
    window.__prWorkerInjected = true;
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", () => setTimeout(run, 1200), { once: true });
    } else {
      setTimeout(run, 1200);
    }
  }
})();
