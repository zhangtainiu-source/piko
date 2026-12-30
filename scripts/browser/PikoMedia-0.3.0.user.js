// ==UserScript==
// @name         Piko 网页媒体助手
// @namespace    local.piko.media
// @version      0.3.0
// @description  当前页媒体选择、下载、复制及清单导出，保留圈圈粉列表扫描。基于 DSH 的圈圈粉下载器 1.0.0。
// @author       DSH / Piko
// @match        https://*/*
// @match        http://*/*
// @run-at       document-idle
// @grant        none
// @noframes
// ==/UserScript==

/* eslint-disable no-console */
(function () {
  'use strict';

  const ROOT_ID = 'piko-media-local';
  const qqf = /^(www\.)?quanquanfen\.com$/i.test(location.hostname);
  let scannedUrl = '';
  if (document.getElementById(ROOT_ID)) return;

  // ---------------- 可调整参数 ----------------
  const SCAN_DELAY_MS = 1500;                         // 扫描列表页时，每篇帖子之间的等待时间
  const SCAN_JITTER_MS = 500;                         // 额外随机等待，避免固定节奏触发站点限流
  const DOWNLOAD_DELAY_MS = 300;                      // 连续下载之间的间隔
  const CACHE_TTL_MS = 30 * 60 * 1000;                // 帖子解析结果缓存 30 分钟
  const CACHE_PREFIX = 'qqf-media-cache-v1:';
  const POST_PATH_RE = /\/post\/(\d+)\.html(?:[?#]|$)/;

  // 如果脚本以浏览器扩展内容脚本的身份运行，则使用扩展后台的下载能力
  const extensionRuntime = (function () {
    try {
      if (typeof chrome !== 'undefined' && chrome.runtime && chrome.runtime.id &&
          typeof chrome.runtime.sendMessage === 'function') {
        return chrome.runtime;
      }
    } catch (err) { /* ignore */ }
    return null;
  })();

  // ---------------- 通用工具 ----------------
  function sleep(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
  }

  function textOf(node) {
    if (!node) return '';
    return String(node.textContent || '').replace(/\s+/g, ' ').trim();
  }

  function absoluteUrl(raw, base) {
    if (!raw || !raw.trim() || raw.trim().startsWith('#')) return '';
    try {
      const parsed = new URL(raw, base || location.href);
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return '';
      if (parsed.username || parsed.password) return '';
      parsed.hash = '';
      return parsed.href;
    } catch (err) {
      return '';
    }
  }

  function extFromUrl(url, type) {
    const clean = String(url || '').split('#')[0].split('?')[0];
    const match = clean.match(/\.([a-z0-9]{2,6})$/i);
    if (match) {
      let ext = match[1].toLowerCase();
      if (ext === 'jpeg') ext = 'jpg';
      if (/^(jpg|png|gif|webp|bmp|avif|heic|heif|m3u8|mp4|m4v|mov|webm|mkv|flv)$/.test(ext)) return ext;
    }
    return type === 'video' ? 'mp4' : 'jpg';
  }

  function safeFilename(input, maxLength) {
    let value = String(input == null ? '' : input)
      .replace(/[\u0000-\u001f\u007f]/g, ' ')
      .replace(/[\\/:*?"<>|]/g, ' ')
      .replace(/\s+/g, ' ')
      .trim();
    if (maxLength) {
      const chars = Array.from(value);
      if (chars.length > maxLength) value = chars.slice(0, maxLength).join('').trim();
    }
    value = value.replace(/^[.\s]+|[.\s]+$/g, '');
    if (!value) return 'media';
    if (/^(con|prn|aux|nul|com\d|lpt\d)(?:\.|$)/i.test(value)) value = '_' + value;
    return value;
  }

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text != null) node.textContent = text;
    return node;
  }

  function getArticlePostId() {
    const article = document.querySelector('article[id^="post-"]');
    if (article) {
      const id = article.id.replace(/^post-/, '');
      if (id) return id;
    }
    return '';
  }

  function rateLimitError() {
    const error = new Error('访问受限');
    error.code = 'RATE_LIMITED';
    return error;
  }

  // ---------------- 帖子缓存 ----------------
  function readCache(url) {
    try {
      const raw = sessionStorage.getItem(CACHE_PREFIX + url);
      if (!raw || !raw.trim() || raw.trim().startsWith('#')) return null;
      const record = JSON.parse(raw);
      if (!record || !record.ts || Date.now() - record.ts > CACHE_TTL_MS) {
        sessionStorage.removeItem(CACHE_PREFIX + url);
        return null;
      }
      if (!record.payload || !Array.isArray(record.payload.media)) {
        sessionStorage.removeItem(CACHE_PREFIX + url);
        return null;
      }
      return record.payload;
    } catch (err) {
      return null;
    }
  }

  function writeCache(url, payload) {
    try {
      sessionStorage.setItem(CACHE_PREFIX + url, JSON.stringify({ ts: Date.now(), payload: payload }));
    } catch (err) { /* 存储已满或被禁用时忽略 */ }
  }

  function removeCache(url) {
    try { sessionStorage.removeItem(CACHE_PREFIX + url); } catch (err) { /* ignore */ }
  }

  // ---------------- 页面状态 ----------------
  let pageType = 'other'; // 'post' | 'list' | 'other'
  let pageLinks = [];
  let pageTitle = '';

  const store = {
    posts: [],
    selected: new Set(),
    scanning: false,
    scanAbort: false,
    scanController: null,
    scanDone: 0,
    scanTotal: 0,
    scanSkipped: 0,
    hasScanned: false,
    downloading: false,
    downloadCancel: false,
    downloadAbort: null,
    downloadDone: 0,
    downloadTotal: 0
  };

  // ---------------- 媒体提取 ----------------
  function pickImageSrc(img) {
    const parent = img.closest('a[href]');
    const full = parent && parent.getAttribute('href');
    if (full && /\.(?:jpe?g|png|webp|gif|avif|heic|heif|bmp)(?:[?#]|$)/i.test(full)) return full;
    const original = img.getAttribute('data-original') || img.getAttribute('data-full');
    if (original && !/^(data|blob):/i.test(original)) return original;
    const candidates = (img.getAttribute('data-srcset') || img.getAttribute('srcset') || '').trim();
    if (candidates && !/data:/i.test(candidates)) {
      const options = candidates.split(/,\s*/).map(x => x.trim().match(/^(\S+)\s+([\d.]+)[wx]$/)).filter(Boolean);
      if (options.length) return options.sort((a,b)=>Number(b[2])-Number(a[2]))[0][1];
    }
    const attrs = [ 'data-src', 'data-lazy-src', 'data-lazy', 'data-echo'];
    for (let i = 0; i < attrs.length; i++) {
      const value = img.getAttribute(attrs[i]);
      if (value && !/^data:/i.test(value.trim())) return value.trim();
    }
    const current = img.currentSrc;
    if (current && /^https?:/i.test(current)) return current;
    return img.getAttribute('src') || '';
  }

  function extractMedia(doc, pageUrl) {
    const scope = !qqf ? doc.body : doc.querySelector('.post-body') || doc.querySelector('.post-content') || doc.body;
    const titleNode = doc.querySelector('.post-title') || doc.querySelector('h1.entry-title') || doc.querySelector('h1');
    const title = textOf(titleNode) || String(doc.title || '');
    const postId = ((pageUrl || '').match(POST_PATH_RE) || [])[1] || '';
    const media = [];
    if (!scope) return { title: title, postId: postId, media: media };

    const seen = new Set();
    function add(type, rawUrl, poster) {
      const url = absoluteUrl(rawUrl, doc === document ? document.baseURI : pageUrl);
      if (!url || seen.has(url)) return;
      // HLS 播放列表本身不是可下载的视频文件，直接忽略
      if (qqf && /\.m3u8(?:[?#]|$)/i.test(url)) return;
      seen.add(url);
      media.push({
        type: type,
        url: url,
        poster: poster ? absoluteUrl(poster, pageUrl) : ''
      });
    }

    // 图片
    scope.querySelectorAll('img').forEach(function (img) {
      if (!qqf && img.naturalWidth && Math.max(img.naturalWidth,img.naturalHeight)<96 &&
          !img.closest('a[href]') && !img.matches('[srcset],[data-src],[data-original],[data-full],[data-srcset],[data-lazy-src]')) return;
      const src = pickImageSrc(img);
      if (src) add('image', src, '');
    });

    // 视频标签（兼容懒加载属性）
    scope.querySelectorAll('video').forEach(function (video) {
      const poster = video.getAttribute('poster') || video.getAttribute('data-poster') || '';
      function handleNode(node) {
        ['src', 'data-src', 'data-video-src', 'data-url'].forEach(function (attr) {
          const value = node.getAttribute(attr);
          if (value) add('video', value, poster);
        });
      }
      if (video.currentSrc) add('video', video.currentSrc, poster);
      handleNode(video);
      video.querySelectorAll('source').forEach(handleNode);
    });

    // 正文里的视频直链
    scope.querySelectorAll('a[href]').forEach(function (link) {
      const href = link.getAttribute('href') || '';
      if (/\.(jpe?g|png|webp|gif|avif|heic|heif|bmp)(?:[?#]|$)/i.test(href)) add('image', href, '');
      if (/\.(mp4|m4v|mov|webm|flv|mkv|m3u8)(?:[?#]|$)/i.test(href)) add('video', href, '');
    });

    return { title: title, postId: postId, media: media };
  }

  function collectPostLinks() {
    const map = new Map();

    function addFromLink(link) {
      if (!link) return;
      const url = absoluteUrl(link.getAttribute('href'));
      if (!url || new URL(url).origin !== location.origin || !POST_PATH_RE.test(url)) return;
      const title = textOf(link) || textOf(link.closest('.post-title'));
      map.set(url, title);
    }

    document.querySelectorAll('article.post-card .post-title a[href], article.post-card h2 a[href]').forEach(addFromLink);
    if (!map.size) {
      document.querySelectorAll('article.post-card a[href*="/post/"]').forEach(addFromLink);
    }

    const result = [];
    map.forEach(function (title, url) {
      result.push({
        url: url,
        title: title,
        postId: (url.match(POST_PATH_RE) || [])[1] || ''
      });
    });
    return result;
  }

  function makePost(input) {
    const url = input.url || location.href.split('#')[0];
    const postId = String(input.postId || (url.match(POST_PATH_RE) || [])[1] || 'post');
    const title = input.title || '';
    const baseName = safeFilename(title || ('帖子' + postId), 44);
    const media = (input.media || []).map(function (item, index) {
      const seq = String(index + 1).padStart(2, '0');
      return {
        type: item.type,
        url: item.url,
        poster: item.poster || '',
        key: url + '|' + item.url,
        filename: postId + '_' + baseName + '_' + seq + '.' + extFromUrl(item.url, item.type)
      };
    });
    return { key: url, id: postId, url: url, title: title, media: media };
  }

  async function fetchPostMedia(url, signal, useCache) {
    if (useCache) {
      const cached = readCache(url);
      if (cached) return cached;
    }
    const response = await fetch(url, {
      credentials: 'same-origin',
      signal: signal,
      headers: { Accept: 'text/html,application/xhtml+xml' }
    });
    if (!response.ok) {
      if (response.status === 429 || response.status === 403) throw rateLimitError();
      throw new Error('HTTP ' + response.status);
    }
    const html = await response.text();
    if (/访问受限/.test(html)) throw rateLimitError();
    const doc = new DOMParser().parseFromString(html, 'text/html');
    if (!doc.querySelector('.post-body') && !doc.querySelector('.post-content')) {
      throw new Error('页面结构无法识别');
    }
    const data = extractMedia(doc, url);
    writeCache(url, data);
    return data;
  }

  // ---------------- 下载 ----------------
  function sendToBackground(message) {
    return new Promise(function (resolve, reject) {
      try {
        extensionRuntime.sendMessage(message, function (response) {
          const lastError = extensionRuntime.lastError;
          if (lastError) {
            reject(new Error(lastError.message || '扩展通信失败'));
            return;
          }
          resolve(response);
        });
      } catch (err) {
        reject(err);
      }
    });
  }

  async function extensionDownload(media) {
    const response = await sendToBackground({
      type: 'QQF_DOWNLOAD',
      url: media.url,
      filename: media.filename
    });
    if (!response || !response.ok) {
      throw new Error((response && response.error) || '扩展下载失败');
    }
  }

  async function blobDownload(media) {
    const controller = new AbortController();
    store.downloadAbort = controller;
    try {
      const response = await fetch(media.url, {
        signal: controller.signal,
        credentials: 'omit'
      });
      if (!response.ok) throw new Error('HTTP ' + response.status);
      const mime = response.headers.get('content-type') || '';
      if (/html|json|mpegurl|^text\//i.test(mime)) throw new Error('响应不是媒体文件');
      const blob = await response.blob();
      if (!blob || blob.size === 0) throw new Error('文件为空');

      const objectUrl = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = objectUrl;
      link.download = media.filename;
      link.rel = 'noopener';
      link.style.display = 'none';
      (document.body || document.documentElement).appendChild(link);
      link.click();
      window.setTimeout(function () {
        if (link.parentNode) link.parentNode.removeChild(link);
        URL.revokeObjectURL(objectUrl);
      }, 15000);
    } finally {
      if (store.downloadAbort === controller) store.downloadAbort = null;
    }
  }

  async function downloadOne(media) {
    if (extensionRuntime) {
      try {
        await extensionDownload(media);
        return;
      } catch (err) {
        const message = (err && err.message) || '';
        // 只有“后台不存在”这类通信错误才回退到浏览器下载
        if (!/Receiving end does not exist|Could not establish connection|message port closed/i.test(message)) {
          throw err;
        }
      }
    }
    await blobDownload(media);
  }

  // ---------------- 界面样式 ----------------
  const CSS = `
:host { all: initial; }
[hidden] { display: none !important; }
*, *::before, *::after { box-sizing: border-box; }
.qqf-root {
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", "Noto Sans SC", sans-serif;
  font-size: 13px;
  line-height: 1.45;
  color: #1f2937;
  text-align: left;
  -webkit-font-smoothing: antialiased;
}
.qqf-root button, .qqf-root input, .qqf-root a { font-family: inherit; }
.qqf-fab {
  position: fixed; right: 16px; bottom: calc(18px + env(safe-area-inset-bottom, 0px));
  display: inline-flex; align-items: center; gap: 6px;
  height: 42px; padding: 0 14px 0 12px;
  border: 0; border-radius: 999px;
  background: #1f2430; color: #fff;
  font-size: 13px; font-weight: 600; letter-spacing: .2px;
  cursor: pointer; pointer-events: auto; user-select: none;
  box-shadow: 0 10px 28px rgba(15, 23, 42, .32), 0 2px 6px rgba(15, 23, 42, .18);
  z-index: 2147483646;
  transition: transform .16s ease, background .16s ease;
}
.qqf-fab:hover { background: #2b3243; transform: translateY(-1px); }
.qqf-fab:active { transform: translateY(0); }
.qqf-fab svg { display: block; }
.qqf-badge {
  min-width: 18px; height: 18px; padding: 0 5px;
  border-radius: 9px; background: #ff4f6d; color: #fff;
  font-size: 11px; line-height: 18px; font-weight: 700; text-align: center;
}
.qqf-panel {
  position: fixed; right: 16px; bottom: 70px;
  width: 390px; max-width: calc(100vw - 24px);
  max-height: min(76vh, 720px);
  display: flex; flex-direction: column;
  background: #fff; color: #1f2937;
  border: 1px solid rgba(15, 23, 42, .08);
  border-radius: 16px; overflow: hidden;
  box-shadow: 0 24px 64px rgba(15, 23, 42, .28), 0 4px 14px rgba(15, 23, 42, .12);
  pointer-events: auto;
  z-index: 2147483646;
}
.qqf-head {
  display: flex; align-items: center; justify-content: space-between;
  padding: 11px 14px; background: #1f2430; color: #fff;
}
.qqf-title { font-size: 14px; font-weight: 700; }
.qqf-close {
  border: 0; background: transparent; color: #fff; opacity: .75;
  width: 28px; height: 28px; border-radius: 8px;
  font-size: 22px; line-height: 1; cursor: pointer;
  display: flex; align-items: center; justify-content: center;
}
.qqf-close:hover { opacity: 1; background: rgba(255, 255, 255, .12); }
.qqf-sub {
  padding: 8px 14px; background: #f7f8fb; border-bottom: 1px solid #eef0f4;
  color: #6b7280; font-size: 11.5px; word-break: break-word;
}
.qqf-toolbar { display: flex; flex-wrap: wrap; gap: 6px; padding: 9px 12px; border-bottom: 1px solid #eef0f4; }
.qqf-btn {
  appearance: none; border: 1px solid #dfe3ea; background: #fff; color: #374151;
  padding: 5px 9px; border-radius: 8px; font-size: 12px; line-height: 1.2;
  cursor: pointer; white-space: nowrap;
}
.qqf-btn:hover:not(:disabled) { background: #f4f6fa; border-color: #cfd5df; }
.qqf-btn.primary { background: #ff4f6d; border-color: #ff4f6d; color: #fff; font-weight: 600; }
.qqf-btn.primary:hover:not(:disabled) { background: #e83f5c; border-color: #e83f5c; }
.qqf-btn:disabled { opacity: .5; cursor: not-allowed; }
.qqf-status { padding: 8px 14px; border-bottom: 1px solid #eef0f4; color: #6b7280; font-size: 11.5px; word-break: break-word; }
.qqf-progress { height: 4px; margin-top: 6px; background: #eef0f4; border-radius: 2px; overflow: hidden; }
.qqf-progress > i { display: block; height: 100%; width: 0; background: #ff4f6d; border-radius: 2px; transition: width .18s ease; }
.qqf-list { flex: 1 1 auto; min-height: 96px; overflow: auto; padding: 8px 8px 10px; -webkit-overflow-scrolling: touch; }
.qqf-empty { padding: 24px 16px; text-align: center; color: #8a93a6; font-size: 12px; line-height: 1.7; }
.qqf-post { margin: 0 0 10px; border: 1px solid #ebeef3; border-radius: 10px; overflow: hidden; background: #fff; }
.qqf-post:last-child { margin-bottom: 0; }
.qqf-post-head { padding: 7px 9px; background: #fafbfc; border-bottom: 1px solid #eef0f4; }
.qqf-post-label { display: flex; align-items: flex-start; gap: 7px; cursor: pointer; }
.qqf-post-title { flex: 1; min-width: 0; color: #1f2937; font-size: 12px; font-weight: 600; line-height: 1.45; word-break: break-word; }
.qqf-post-count { color: #9aa3b5; font-size: 11px; white-space: nowrap; }
.qqf-item { display: flex; align-items: center; gap: 8px; padding: 6px 9px; border-top: 1px solid #f3f5f8; }
.qqf-item:first-of-type { border-top: 0; }
.qqf-check { flex: 0 0 auto; width: 15px; height: 15px; margin: 0; accent-color: #ff4f6d; cursor: pointer; }
.qqf-thumb { width: 44px; height: 44px; flex: 0 0 auto; border-radius: 8px; object-fit: cover; background: #111827; display: block; }
.qqf-thumb-video { display: flex; align-items: center; justify-content: center; color: #fff; font-size: 13px; background: #111827; }
.qqf-meta { flex: 1; min-width: 0; }
.qqf-name { color: #4b5563; font-size: 11px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.qqf-url { margin-top: 2px; color: #9aa3b5; font-size: 10px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.qqf-open { flex: 0 0 auto; color: #d94f70; font-size: 11px; text-decoration: none; padding: 4px 2px; }
.qqf-open:hover { text-decoration: underline; }
.qqf-foot { flex: 0 0 auto; padding: 9px 12px; border-top: 1px solid #eef0f4; background: #fff; }
.qqf-info { margin-bottom: 7px; color: #6b7280; font-size: 11.5px; }
.qqf-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.qqf-actions .qqf-btn { flex: 1; padding: 8px 10px; font-size: 12.5px; }
.qqf-actions .qqf-btn.primary { flex: 1.6; }
.qqf-toast {
  position: fixed; left: 50%; top: 16px; transform: translateX(-50%);
  max-width: calc(100vw - 32px); padding: 9px 14px; border-radius: 10px;
  background: rgba(17, 24, 39, .92); color: #fff; font-size: 12px; line-height: 1.4;
  box-shadow: 0 8px 24px rgba(0, 0, 0, .25); z-index: 2147483647; pointer-events: none;
  text-align: center;
}
@media (max-width: 520px) {
  .qqf-fab { right: 12px; bottom: 14px; height: 40px; padding: 0 12px 0 10px; }
  .qqf-panel { right: 10px; left: 10px; width: auto; bottom: 62px; max-height: 74vh; }
  .qqf-toast { top: 12px; }
}
`;

  const HTML = `
<button class="qqf-fab" type="button" title="Piko 媒体下载" aria-label="打开Piko 媒体下载面板">
  <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v12"></path><path d="m7 10 5 5 5-5"></path><path d="M5 21h14"></path></svg>
  <span>Piko</span>
  <span class="qqf-badge" hidden></span>
</button>
<div class="qqf-panel" hidden>
  <div class="qqf-head">
    <span class="qqf-title">Piko · 网页媒体</span>
    <button class="qqf-close" type="button" title="关闭" aria-label="关闭面板">×</button>
  </div>
  <div class="qqf-sub"></div>
  <div class="qqf-toolbar">
    <button class="qqf-btn" type="button" data-act="select-all">全选</button>
    <button class="qqf-btn" type="button" data-act="clear">清空</button>
    <button class="qqf-btn" type="button" data-act="select-images">仅图片</button>
    <button class="qqf-btn" type="button" data-act="select-videos">仅视频</button>
    <button class="qqf-btn" type="button" data-act="copy" >复制链接</button>
    <button class="qqf-btn primary" type="button" data-act="send">发送至 Piko</button>
    <button class="qqf-btn" type="button" hidden data-act="reopen">打开 Piko</button>
    <button class="qqf-btn" type="button" data-act="manifest" title="复制 JSON，需客户端支持">复制清单</button>
  </div>
  <div class="qqf-status" hidden>
    <div class="qqf-status-text"></div>
    <div class="qqf-progress" hidden><i></i></div>
  </div>
  <div class="qqf-list"></div>
  <div class="qqf-foot">
    <div class="qqf-info"></div>
    <div class="qqf-actions">
      <button class="qqf-btn" type="button" data-act="scan" hidden></button>
      <button class="qqf-btn" type="button" data-act="stop" hidden>停止</button>
      <button class="qqf-btn primary" type="button" data-act="download">下载选中</button>
    </div>
  </div>
</div>
<div class="qqf-toast" hidden></div>
`;

  const host = document.createElement('div');
  host.id = ROOT_ID;
  host.style.cssText = 'all: initial; display: block; position: fixed; inset: 0; z-index: 2147483647; pointer-events: none;';
  (document.body || document.documentElement).appendChild(host);
  const shadow = host.attachShadow({ mode: 'closed' });
  const styleNode = document.createElement('style');
  styleNode.textContent = CSS;
  shadow.appendChild(styleNode);
  const root = document.createElement('div');
  root.className = 'qqf-root';
  root.innerHTML = HTML;
  shadow.appendChild(root);

  const ui = {
    fab: root.querySelector('.qqf-fab'),
    badge: root.querySelector('.qqf-badge'),
    panel: root.querySelector('.qqf-panel'),
    close: root.querySelector('.qqf-close'),
    sub: root.querySelector('.qqf-sub'),
    toolbar: root.querySelector('.qqf-toolbar'),
    status: root.querySelector('.qqf-status'),
    statusText: root.querySelector('.qqf-status-text'),
    progress: root.querySelector('.qqf-progress'),
    progressBar: root.querySelector('.qqf-progress i'),
    list: root.querySelector('.qqf-list'),
    info: root.querySelector('.qqf-info'),
    scanBtn: root.querySelector('[data-act="scan"]'),
    stopBtn: root.querySelector('[data-act="stop"]'),
    downloadBtn: root.querySelector('[data-act="download"]'),
    toast: root.querySelector('.qqf-toast')
  };

  // 防止点击插件界面时触发网站自己的全局点击事件
  ['click', 'mousedown', 'mouseup', 'pointerdown', 'pointerup', 'touchstart', 'touchend', 'keydown', 'keyup']
    .forEach(function (eventName) {
      root.addEventListener(eventName, function (event) { event.stopPropagation(); }, false);
    });

  // ---------------- 界面逻辑 ----------------
  let toastTimer = null;

  function setStatus(message, progress) {
    if (!message) {
      ui.status.hidden = true;
      return;
    }
    ui.status.hidden = false;
    ui.statusText.textContent = message;
    if (typeof progress === 'number') {
      ui.progress.hidden = false;
      const ratio = Math.max(0, Math.min(1, progress));
      ui.progressBar.style.width = Math.round(ratio * 100) + '%';
    } else {
      ui.progress.hidden = true;
      ui.progressBar.style.width = '0%';
    }
  }

  function toast(message) {
    ui.toast.textContent = message;
    ui.toast.hidden = false;
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { ui.toast.hidden = true; }, 3200);
  }

  function togglePanel(forceOpen) {
    const open = typeof forceOpen === 'boolean' ? forceOpen : ui.panel.hidden;
    if (open && scannedUrl !== location.href && !store.scanning && !store.downloading) init();
    ui.panel.hidden = !open;
    ui.fab.setAttribute('aria-expanded', open ? 'true' : 'false');
  }

  function renderList() {
    ui.list.textContent = '';
    if (!store.posts.length) {
      const empty = el('div', 'qqf-empty');
      if (store.scanning) {
        empty.textContent = '正在扫描本页帖子，请稍候…';
      } else if (pageType === 'post') {
        empty.textContent = '本页没有发现可下载的图片或视频。';
      } else if (pageType === 'list' && store.hasScanned) {
        empty.textContent = '扫描完成，本页没有找到可下载的图片或视频。';
      } else if (pageType === 'list') {
        empty.textContent = '点击下方「扫描本页 ' + pageLinks.length + ' 篇帖子」，提取本页所有帖子的图片和视频。';
      } else {
        empty.textContent = '请打开圈圈粉的帖子页或列表页。';
      }
      ui.list.appendChild(empty);
      refreshUi();
      return;
    }

    const fragment = document.createDocumentFragment();
    store.posts.forEach(function (post) {
      const group = el('div', 'qqf-post');
      const head = el('div', 'qqf-post-head');
      const label = el('label', 'qqf-post-label');
      const postCheck = el('input', 'qqf-check');
      postCheck.type = 'checkbox';
      postCheck.dataset.role = 'post';
      postCheck.dataset.post = post.key;
      const title = el('span', 'qqf-post-title', post.title || ('帖子 ' + post.id));
      title.title = post.title || '';
      const count = el('span', 'qqf-post-count', post.media.length + ' 项');
      label.append(postCheck, title, count);
      head.appendChild(label);
      group.appendChild(head);

      post.media.forEach(function (media) {
        const row = el('div', 'qqf-item');
        const mediaCheck = el('input', 'qqf-check');
        mediaCheck.type = 'checkbox';
        mediaCheck.dataset.role = 'media';
        mediaCheck.dataset.key = media.key;

        let thumb;
        if (media.type === 'image' || media.poster) {
          const image = el('img', 'qqf-thumb');
          image.alt = '';
          image.loading = 'lazy';
          image.src = media.type === 'image' ? media.url : media.poster;
          image.addEventListener('error', function () {
            image.replaceWith(el('div', 'qqf-thumb qqf-thumb-video', media.type === 'video' ? '▶' : '图'));
          }, { once: true });
          thumb = image;
        } else {
          thumb = el('div', 'qqf-thumb qqf-thumb-video', '▶');
        }

        const meta = el('div', 'qqf-meta');
        const name = el('div', 'qqf-name', (/\.m3u8$/i.test(media.filename) ? '仅复制播放列表 · ' : '') + media.filename);
        name.title = media.filename;
        const url = el('div', 'qqf-url', media.url);
        url.title = media.url;
        meta.append(name, url);

        const open = el('a', 'qqf-open', '打开');
        open.href = media.url;
        open.target = '_blank';
        open.rel = 'noopener noreferrer';

        row.append(mediaCheck, thumb, meta, open);
        group.appendChild(row);
      });

      fragment.appendChild(group);
    });
    ui.list.appendChild(fragment);
    refreshUi();
  }

  function refreshUi() {
    const busy = store.scanning || store.downloading;
    let total = 0;
    store.posts.forEach(function (post) { total += post.media.length; });
    const selected = store.selected.size;

    if (total > 0) {
      ui.badge.hidden = false;
      ui.badge.textContent = total > 999 ? '999+' : String(total);
    } else {
      ui.badge.hidden = true;
    }

    if (store.scanning) {
      ui.sub.textContent = '正在扫描帖子（' + store.scanDone + '/' + store.scanTotal + '）…';
    } else if (pageType === 'post') {
      const titleText = store.posts[0] ? store.posts[0].title : (pageTitle || '帖子详情');
      ui.sub.textContent = (qqf ? '帖子：' : '网页：') + (titleText || '帖子详情');
    } else if (pageType === 'list') {
      ui.sub.textContent = '列表页 · 本页共 ' + pageLinks.length + ' 篇帖子';
    } else {
      ui.sub.textContent = '请打开圈圈粉的帖子页或列表页';
    }

    if (pageType === 'list') {
      ui.scanBtn.hidden = busy;
      ui.scanBtn.disabled = busy;
      ui.scanBtn.textContent = store.hasScanned
        ? '重新扫描本页（' + pageLinks.length + ' 篇）'
        : '扫描本页 ' + pageLinks.length + ' 篇帖子';
    } else {
      ui.scanBtn.hidden = busy;
      ui.scanBtn.disabled = busy;
      ui.scanBtn.textContent = '重新识别';
    }
    ui.stopBtn.hidden = !busy;
    ui.stopBtn.textContent = store.scanning ? '停止扫描' : '停止下载';
    ui.downloadBtn.disabled = busy || selected === 0;
    ui.downloadBtn.textContent = store.downloading
      ? '下载中 ' + store.downloadDone + '/' + store.downloadTotal
      : '下载选中 (' + selected + ')';

    ui.toolbar.querySelectorAll('button').forEach(function (button) {
      button.disabled = busy || total === 0;
    });
    ui.list.style.pointerEvents = busy ? 'none' : '';
    ui.list.style.opacity = busy ? '0.65' : '';
    ui.info.textContent = total > 0 ? ('已选 ' + selected + ' / 共 ' + total + ' 个媒体') : '未找到媒体';

    ui.list.querySelectorAll('input[type="checkbox"][data-role="media"]').forEach(function (checkbox) {
      checkbox.checked = store.selected.has(checkbox.dataset.key);
    });
    ui.list.querySelectorAll('input[type="checkbox"][data-role="post"]').forEach(function (checkbox) {
      const post = store.posts.find(function (item) { return item.key === checkbox.dataset.post; });
      if (!post) return;
      let checkedCount = 0;
      post.media.forEach(function (media) {
        if (store.selected.has(media.key)) checkedCount += 1;
      });
      checkbox.checked = checkedCount > 0 && checkedCount === post.media.length;
      checkbox.indeterminate = checkedCount > 0 && checkedCount < post.media.length;
    });
  }

  function selectAll() {
    store.selected.clear();
    store.posts.forEach(function (post) {
      post.media.forEach(function (media) { store.selected.add(media.key); });
    });
    refreshUi();
  }

  function clearSelection() {
    store.selected.clear();
    refreshUi();
  }

  function selectType(type) {
    store.selected.clear();
    store.posts.forEach(function (post) {
      post.media.forEach(function (media) {
        if (media.type === type) store.selected.add(media.key);
      });
    });
    refreshUi();
  }

  function legacyCopy(text) {
    const textarea = document.createElement('textarea');
    textarea.value = text;
    textarea.setAttribute('readonly', '');
    textarea.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0;';
    (document.body || document.documentElement).appendChild(textarea);
    textarea.select();
    textarea.setSelectionRange(0, textarea.value.length);
    let ok = false;
    try { ok = document.execCommand('copy'); } catch (err) { ok = false; }
    textarea.remove();
    return ok;
  }

  async function copyLinks(manifest = false, launch = false) {
    const items = [];
    const seen = new Set();
    store.posts.forEach(function (post) {
      post.media.forEach(function (media) {
        if (store.selected.has(media.key) && !seen.has(media.url)) {
          seen.add(media.url);
          items.push(media);
        }
      });
    });
    if (!items.length) {
      toast('没有可复制的链接');
      return;
    }
    if (launch) {
      const supported = items.filter(m => {
        const u = new URL(m.url);
        return u.protocol === 'https:' && !u.port && !/\.(m3u8|mpd)$/i.test(u.pathname);
      });
      if (!supported.length) return toast('没有适合导入的 HTTPS 直链');
      if (supported.length > 100) return toast('请分批选择，每次最多 100 条');
      if (supported.length !== items.length && !window.confirm('跳过非 HTTPS 或播放列表，发送 ' + supported.length + ' 条直链？')) return;
      items.splice(0,items.length,...supported);
    }
    const text = manifest ? JSON.stringify({
      schema:'piko.media.v1', origin:location.origin, title:document.title,
      items:items.map(({type,url,filename})=>({type,url,filename}))
    }) : items.map(function (media) { return media.url; }).join('\n');
    if (launch && new Blob([text]).size > 524288) return toast('清单过大，请减少选择');
    let ok = false;
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        await navigator.clipboard.writeText(text);
        ok = true;
      }
    } catch (err) { ok = false; }
    if (!ok) ok = legacyCopy(text);
    if (!ok) {
      const area = el('textarea');
      area.value = text;
      area.readOnly = true;
      area.style.cssText='width:100%;font-size:16px;height:90px';
      ui.list.prepend(area);
      area.focus(); area.select();
    }
    if (ok && launch) {
      toast('清单已复制。如未跳转，请点「打开 Piko」');
      const retry = root.querySelector('[data-act="reopen"]');
      retry.hidden = false;
      location.href = 'piko://import';
      return;
    }
    toast(ok ? ('已复制 ' + items.length + (manifest ? ' 项清单' : ' 个链接')) : '复制失败，请手动复制');
  }

  async function scanListing(force) {
    if (store.scanning || store.downloading) return;
    pageLinks = collectPostLinks();
    if (!pageLinks.length) {
      toast('本页没有找到帖子链接');
      return;
    }
    if (force) {
      pageLinks.forEach(function (link) { removeCache(link.url); });
    }

    store.scanning = true;
    store.scanAbort = false;
    store.scanController = null;
    store.scanDone = 0;
    store.scanTotal = pageLinks.length;
    store.scanSkipped = 0;
    store.posts = [];
    store.selected.clear();
    renderList();
    setStatus('正在扫描 0/' + pageLinks.length + ' 篇帖子…', 0);

    let found = [];
    let interruption = '';
    let lastError = '';

    for (let i = 0; i < pageLinks.length; i++) {
      if (store.scanAbort) break;
      const link = pageLinks[i];
      setStatus('正在扫描 ' + (i + 1) + '/' + pageLinks.length + ' 篇帖子…', i / pageLinks.length);
      const controller = new AbortController();
      store.scanController = controller;
      try {
        const data = await fetchPostMedia(link.url, controller.signal, !force);
        if (data.media && data.media.length) {
          found.push(makePost({
            url: link.url,
            title: data.title || link.title,
            postId: data.postId || link.postId,
            media: data.media
          }));
        } else {
          store.scanSkipped += 1;
        }
      } catch (err) {
        if (err && err.code === 'RATE_LIMITED') {
          interruption = '网站提示访问受限，已停止扫描。请等待几分钟后再试。';
          store.scanDone = i + 1;
          break;
        }
        if (err && err.name === 'AbortError') {
          interruption = '扫描已停止。';
          store.scanDone = i + 1;
          break;
        }
        lastError = (err && err.message) ? err.message : String(err);
        store.scanSkipped += 1;
      }
      store.scanDone = i + 1;
      if (i < pageLinks.length - 1 && !store.scanAbort) {
        await sleep(SCAN_DELAY_MS + Math.floor(Math.random() * SCAN_JITTER_MS));
      }
    }

    if (store.scanAbort && !interruption) interruption = '扫描已停止。';

    store.scanning = false;
    store.scanAbort = false;
    store.scanController = null;
    store.hasScanned = true;
    const unique = new Set();
    found = found.filter(post => {
      post.media = post.media.filter(item => {
        if (unique.has(item.url)) return false;
        unique.add(item.url);
        return true;
      });
      return post.media.length;
    });
    store.posts = found;
    store.selected = new Set();
    found.forEach(function (post) {
      post.media.forEach(function (media) { store.selected.add(media.key); });
    });

    let totalMedia = 0;
    found.forEach(function (post) { totalMedia += post.media.length; });

    renderList();
    let message = '扫描' + (interruption ? '中止' : '完成') +
      '：已检查 ' + store.scanDone + '/' + pageLinks.length + ' 篇，找到 ' + found.length + ' 篇含媒体';
    if (totalMedia) message += '（共 ' + totalMedia + ' 个）';
    if (store.scanSkipped) message += '，跳过 ' + store.scanSkipped + ' 篇';
    message += '。';
    if (interruption) message += interruption;
    if (lastError) message += ' 最后错误：' + lastError;
    setStatus(message, undefined);
    refreshUi();
    toast(totalMedia ? ('找到 ' + totalMedia + ' 个媒体') : '没有找到可下载的媒体');
  }

  function stopCurrent() {
    if (store.scanning) {
      store.scanAbort = true;
      if (store.scanController) {
        try { store.scanController.abort(); } catch (err) { /* ignore */ }
      }
      setStatus('正在停止扫描…', undefined);
    }
    if (store.downloading) {
      store.downloadCancel = true;
      if (store.downloadAbort) {
        try { store.downloadAbort.abort(); } catch (err) { /* ignore */ }
      }
      setStatus('正在停止下载…', undefined);
    }
  }

  async function downloadSelected() {
    if (store.scanning || store.downloading) return;
    const items = [];
    const seen = new Set();
    store.posts.forEach(function (post) {
      post.media.forEach(function (media) {
        if (store.selected.has(media.key) && !seen.has(media.url)) {
          seen.add(media.url);
          items.push(media);
        }
      });
    });
    if (!items.length) {
      toast('请先选择要下载的媒体');
      return;
    }
    const playlists = items.filter(m=>/\.m3u8$/i.test(m.filename));
    if (playlists.length) {
      if (playlists.length === items.length) return toast('播放列表请使用复制链接');
      if (!window.confirm('将跳过 ' + playlists.length + ' 个播放列表，继续下载其他文件？')) return;
      for (const m of playlists) items.splice(items.indexOf(m),1);
    }
    if (items.length > 80 && !window.confirm('即将下载 ' + items.length + ' 个文件，可能耗时较长，确定继续吗？')) {
      return;
    }

    store.downloading = true;
    store.downloadCancel = false;
    store.downloadAbort = null;
    store.downloadTotal = items.length;
    store.downloadDone = 0;
    refreshUi();
    setStatus('准备下载 ' + items.length + ' 个文件…', 0);

    let ok = 0;
    let fail = 0;
    let lastError = '';

    for (let i = 0; i < items.length; i++) {
      if (store.downloadCancel) break;
      const media = items[i];
      setStatus('正在下载 ' + (i + 1) + '/' + items.length + '：' + media.filename, i / items.length);
      ui.downloadBtn.textContent = '下载中 ' + (i + 1) + '/' + items.length;
      try {
        await downloadOne(media);
        store.selected.delete(media.key);
        ok += 1;
      } catch (err) {
        if (!(err && (err.name === 'AbortError' || store.downloadCancel))) {
          fail += 1;
          lastError = (err && err.message) ? err.message : String(err);
          console.warn('[Piko 媒体下载器] 下载失败：' + media.filename, err);
        }
      }
      store.downloadDone = i + 1;
      if (i < items.length - 1 && !store.downloadCancel) await sleep(DOWNLOAD_DELAY_MS);
    }

    const stopped = store.downloadCancel;
    store.downloading = false;
    store.downloadCancel = false;
    store.downloadAbort = null;
    refreshUi();

    let message = (stopped ? '已停止，' : '') + '已发起下载 ' + ok + (fail ? '，失败 ' + fail : '') + '。';
    if (lastError) message += ' 最后错误：' + lastError;
    setStatus(message, undefined);
    toast(fail ? ('已提交 ' + ok + ' 个，失败 ' + fail + ' 个') : ('已提交下载 ' + ok + ' 个文件'));
  }

  // ---------------- 界面事件 ----------------
  function bindEvents() {
    ui.fab.addEventListener('click', function () { togglePanel(); });
    ui.close.addEventListener('click', function () { togglePanel(false); });

    root.addEventListener('click', function(event) {
      if (scannedUrl && scannedUrl !== location.href && !store.scanning && !store.downloading &&
          event.target.closest('.qqf-panel') && !event.target.closest('.qqf-close')) {
        event.preventDefault(); event.stopPropagation(); init(); toast('页面已变化，已重新识别');
      }
    }, true);
    ui.toolbar.addEventListener('click', function (event) {
      const button = event.target.closest('button[data-act]');
      if (!button) return;
      const action = button.dataset.act;
      if (action === 'select-all') selectAll();
      else if (action === 'clear') clearSelection();
      else if (action === 'select-images') selectType('image');
      else if (action === 'select-videos') selectType('video');
      else if (action === 'send' && event.isTrusted) copyLinks(true,true);
      else if (action === 'reopen' && event.isTrusted) location.href = 'piko://import';
      else if (action === 'manifest') copyLinks(true);
      else if (action === 'copy') copyLinks();
    });

    ui.list.addEventListener('change', function (event) {
      const target = event.target;
      if (!target || target.tagName !== 'INPUT' || target.type !== 'checkbox') return;
      const role = target.dataset.role;
      if (role === 'media') {
        if (target.checked) store.selected.add(target.dataset.key);
        else store.selected.delete(target.dataset.key);
      } else if (role === 'post') {
        const post = store.posts.find(function (item) { return item.key === target.dataset.post; });
        if (!post) return;
        post.media.forEach(function (media) {
          if (target.checked) store.selected.add(media.key);
          else store.selected.delete(media.key);
        });
      }
      refreshUi();
    });

    ui.scanBtn.addEventListener('click', function () { if (pageType === 'list' && scannedUrl === location.href) scanListing(store.hasScanned); else init(true); });
    ui.stopBtn.addEventListener('click', stopCurrent);
    ui.downloadBtn.addEventListener('click', downloadSelected);

    if (extensionRuntime) {
      try {
        extensionRuntime.onMessage.addListener(function (message) {
          if (message && message.type === 'QQF_TOGGLE_PANEL') togglePanel();
        });
      } catch (err) { /* ignore */ }
    }
  }

  function init(keep = false) {
    const same = keep && scannedUrl === location.href;
    const known = new Set(store.posts.flatMap(post => post.media.map(m=>m.key)));
    const previous = new Set(store.selected);
    scannedUrl = location.href;
    store.posts = [];
    store.selected.clear();
    store.hasScanned = false;
    setStatus('', undefined);
    pageLinks = qqf ? collectPostLinks() : [];
    pageType = qqf && pageLinks.length && !document.querySelector('.post-body') &&
      !POST_PATH_RE.test(location.href) ? 'list' : 'post';

    if (pageType === 'post') {
      const currentUrl = location.href.split('#')[0];
      const data = extractMedia(document, currentUrl);
      pageTitle = data.title || '';
      const post = makePost({
        url: currentUrl,
        title: data.title,
        postId: qqf ? data.postId || getArticlePostId() : 'media',
        media: data.media
      });
      if (post.media.length) {
        store.posts = [post];
        post.media.forEach(function (media) {
          if (same ? previous.has(media.key) || (qqf && !known.has(media.key)) : qqf) store.selected.add(media.key);
        });
      }
    }

    renderList();
    refreshUi();
  }

  try {
    bindEvents();
    if (qqf) init();
  } catch (err) {
    console.warn('[Piko 媒体下载器] 初始化失败', err);
  }
})();
