(function () {
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

  function realClick(el) {
    if (!el) return;
    el.scrollIntoView({ behavior: "smooth", block: "center" });
    ["pointerdown", "mousedown", "mouseup", "click"].forEach((type) => {
      el.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, view: window }));
    });
  }

  function hasUnavailableError() {
    const txt = (document.body && document.body.innerText) || "";
    return /sorry, this page isn't available|user not found|page not found/i.test(txt);
  }

  function findFollowBtn() {
    const btns = Array.from(document.querySelectorAll("button, div[role='button']"));
    for (const el of btns) {
      const t = (el.innerText || el.textContent || "").trim().toLowerCase();
      if (t === "following" || t === "requested") return { alreadyFollowing: true, el: null };
    }
    for (const el of btns) {
      const t = (el.innerText || el.textContent || "").trim().toLowerCase();
      if (t === "follow" || t === "follow back") return { alreadyFollowing: false, el };
    }
    return { alreadyFollowing: false, el: null };
  }

  function findLikeBtn() {
    const svgs = Array.from(document.querySelectorAll("svg[aria-label]"));
    for (const svg of svgs) {
      const label = (svg.getAttribute("aria-label") || "").toLowerCase();
      if (label === "unlike") return { alreadyLiked: true, el: null };
      if (label === "like") {
        const btn = svg.closest("button, div[role='button']") || svg.parentElement;
        return { alreadyLiked: false, el: btn };
      }
    }
    return { alreadyLiked: false, el: null };
  }

  async function doFollow(waitMs) {
    const t0 = Date.now();
    while (Date.now() - t0 < waitMs) {
      if (hasUnavailableError()) return { ok: false, status: "skipped", reason: "page_unavailable" };
      const f = findFollowBtn();
      if (f.alreadyFollowing) return { ok: true, status: "completed", reason: "already_following" };
      if (f.el) {
        realClick(f.el);
        await sleep(1600);
        const after = findFollowBtn();
        if (after.alreadyFollowing) return { ok: true, status: "completed", reason: "follow_confirmed" };
      }
      await sleep(800);
    }
    return { ok: false, status: "failed", reason: "no_follow_btn" };
  }

  async function doLike(waitMs) {
    const t0 = Date.now();
    let scrolled = false;
    while (Date.now() - t0 < waitMs) {
      if (hasUnavailableError()) return { ok: false, status: "skipped", reason: "page_unavailable" };
      const l = findLikeBtn();
      if (l.alreadyLiked) return { ok: true, status: "completed", reason: "already_liked" };
      if (l.el) {
        realClick(l.el);
        await sleep(1400);
        if (findLikeBtn().alreadyLiked) return { ok: true, status: "completed", reason: "like_confirmed" };
      } else if (!scrolled && Date.now() - t0 > 3500) {
        scrolled = true;
        window.scrollBy({ top: Math.round(window.innerHeight * 0.75), behavior: "smooth" });
      }
      await sleep(800);
    }
    return { ok: false, status: "failed", reason: "no_like_btn" };
  }

  window.__prStartOrder = async function (cfg) {
    const orderId = String(cfg.orderId || "");
    const action = String(cfg.action || "follow").toLowerCase();
    const mode = String(cfg.mode || "AUTO").toUpperCase();
    const waitMs = Number(cfg.waitMs || 14000);

    if (window.__prActiveOrderId === orderId && window.__prOrderRunning) return;
    window.__prActiveOrderId = orderId;
    window.__prOrderRunning = true;

    let status = "failed";
    let reason = "unknown";

    try {
      await sleep(1200);
      if (action === "like" || mode === "LIKE") {
        const r = await doLike(waitMs);
        status = r.status;
        reason = r.reason;
      } else if (action === "follow_and_like" || mode === "FOLLOW_AND_LIKE") {
        const fr = await doFollow(waitMs);
        if (!fr.ok) {
          status = fr.status;
          reason = fr.reason;
        } else {
          const lr = await doLike(Math.min(waitMs, 9000));
          status = lr.status;
          reason = lr.ok ? `clicked_and_confirmed+${lr.reason}` : `clicked_and_confirmed+${lr.reason}`;
        }
      } else {
        const fr = await doFollow(waitMs);
        status = fr.status;
        reason = fr.reason;
        if (fr.ok && mode === "AUTO" && action.includes("like")) {
          const lr = await doLike(6000);
          reason = lr.ok ? `${fr.reason}+${lr.reason}` : `${fr.reason}+no_like_skipped`;
        }
      }
    } finally {
      window.__prOrderRunning = false;
      if (window.WorkerBridge && typeof window.WorkerBridge.onOrderDone === "function") {
        window.WorkerBridge.onOrderDone(orderId, status, reason);
      }
    }
  };
})();
