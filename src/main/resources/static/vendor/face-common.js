/* 人脸建档 / 核验页面公共交互
   抽出来的原因：两个页面都要处理同一批坑（HEIC 转换、X5 内核解码、上传超时、非 JSON 响应），
   复制一遍就等于以后改两处、漏一处。 */
(function (global) {
  'use strict';

  var TOAST_TIMER = null;

  /* ---------- 提示 ---------- */
  function toast(msg) {
    var el = document.getElementById('toast');
    if (!el) { alert(msg); return; }
    el.textContent = msg;
    el.classList.add('show');
    clearTimeout(TOAST_TIMER);
    TOAST_TIMER = setTimeout(function () { el.classList.remove('show'); }, 2600);
  }

  function escapeHtml(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c];
    });
  }

  function fmtSize(n) {
    if (n == null) return '-';
    if (n < 1024) return n + ' B';
    if (n < 1024 * 1024) return Math.round(n / 1024) + ' KB';
    return (n / 1024 / 1024).toFixed(1) + ' MB';
  }

  /* ---------- 真实格式识别 ----------
     手机浏览器给的 file.type 经常是空的或 application/octet-stream，
     只读前 12 字节判断，顺便识别 HEIC/AVIF 这两种后端解不了的格式。 */
  function sniffKind(file) {
    return new Promise(function (resolve) {
      try {
        var reader = new FileReader();
        reader.onload = function () {
          var b = new Uint8Array(reader.result || []);
          if (b[0] === 0xFF && b[1] === 0xD8 && b[2] === 0xFF) return resolve('JPEG');
          if (b[0] === 0x89 && b[1] === 0x50 && b[2] === 0x4E) return resolve('PNG');
          if (b[0] === 0x52 && b[1] === 0x49 && b[8] === 0x57 && b[9] === 0x45) return resolve('WEBP');
          if (b[0] === 0x47 && b[1] === 0x49 && b[2] === 0x46) return resolve('GIF');
          if (b[4] === 0x66 && b[5] === 0x74 && b[6] === 0x79 && b[7] === 0x70) {
            var brand = '';
            for (var i = 8; i < 12; i++) brand += String.fromCharCode(b[i]);
            brand = brand.toLowerCase();
            if (/^(heic|heix|hevc|hevx|heim|heis|mif1|msf1)/.test(brand)) return resolve('HEIC');
            if (/^(avif|avis)/.test(brand)) return resolve('AVIF');
          }
          resolve('OTHER');
        };
        reader.onerror = function () { resolve('OTHER'); };
        reader.readAsArrayBuffer(file.slice(0, 12));
      } catch (e) { resolve('OTHER'); }
    });
  }

  /* ---------- HEIC 转换 ----------
     懒加载 heic2any（MIT，约 1.3MB，内含 libheif 的 JS 版）。
     不用 HEIC 的机型不会下载这 1.3MB。 */
  function loadHeicLib() {
    if (global.heic2any) return Promise.resolve();
    if (global.__heicLoading) return global.__heicLoading;
    global.__heicLoading = new Promise(function (resolve, reject) {
      var s = document.createElement('script');
      s.src = 'vendor/heic2any.min.js';
      s.onload = function () { global.heic2any ? resolve() : reject(new Error('解码器加载异常')); };
      s.onerror = function () { reject(new Error('解码器下载失败，请检查网络')); };
      document.head.appendChild(s);
    });
    return global.__heicLoading;
  }

  function convertHeic(file) {
    return loadHeicLib().then(function () {
      return Promise.race([
        global.heic2any({ blob: file, toType: 'image/jpeg', quality: 0.92 }),
        new Promise(function (_, rej) {
          setTimeout(function () { rej(new Error('转换超时（超过 25 秒）')); }, 25000);
        })
      ]);
    }).then(function (out) {
      var blob = Array.isArray(out) ? out[0] : out;
      if (!blob || !blob.size) throw new Error('转换结果为空');
      var name = ((file.name || 'photo').replace(/\.[^.]+$/, '') || 'photo') + '.jpg';
      return new File([blob], name, { type: 'image/jpeg' });
    });
  }

  /* ---------- 预览 ---------- */
  function loadOnce(url, timeoutMs) {
    return new Promise(function (resolve, reject) {
      var img = new Image();
      var done = false;
      var timer = setTimeout(function () { finish(reject, new Error('解码超时')); }, timeoutMs);
      function finish(fn, arg) {
        if (done) return;
        done = true;
        clearTimeout(timer);
        fn(arg);
      }
      img.onload = function () { finish(resolve, img); };
      img.onerror = function () { finish(reject, new Error('图片解码失败')); };
      img.src = url;
    });
  }

  function readAsDataURL(file) {
    return new Promise(function (resolve, reject) {
      var reader = new FileReader();
      var done = false;
      var timer = setTimeout(function () { finish(reject, new Error('文件读取超时')); }, 20000);
      function finish(fn, arg) {
        if (done) return;
        done = true;
        clearTimeout(timer);
        fn(arg);
      }
      reader.onload = function () { finish(resolve, reader.result); };
      reader.onerror = function () { finish(reject, new Error('文件读取失败')); };
      try { reader.readAsDataURL(file); } catch (e) { finish(reject, new Error('无法读取文件')); }
    });
  }

  /** 生成展示用 <img>：先试 blob URL（省内存），失败再退回 data URL（X5 兼容路径）。 */
  function previewImage(file) {
    var objUrl = null;
    var release = function () {
      if (objUrl) {
        var u = objUrl;
        setTimeout(function () { try { URL.revokeObjectURL(u); } catch (e) {} }, 6000);
      }
    };
    try {
      objUrl = URL.createObjectURL(file);
    } catch (e) {
      objUrl = null;
    }
    if (!objUrl) {
      return readAsDataURL(file).then(function (u) { return loadOnce(u, 15000); });
    }
    return loadOnce(objUrl, 8000)['catch'](function () {
      return readAsDataURL(file).then(function (u) { return loadOnce(u, 15000); });
    }).then(function (img) {
      release();
      return img;
    }, function (err) {
      release();
      throw err;
    });
  }

  /* ---------- 压缩 ----------
     X5 内核（安卓 QQ/微信）在大图上做 canvas 导出曾静默失败，所以这里全程容错：
     触发线以上才压、6 秒不返回就放弃、导出结果不合法就放弃、压完反而更大也放弃。
     任何一步失败都退回原图，绝不因为"想省流量"把流程卡死。 */
  function compressImage(file, opts) {
    opts = opts || {};
    var maxSide = opts.maxSide || 1600;
    var quality = opts.quality || 0.85;
    var triggerBytes = opts.triggerBytes || 1200 * 1024;
    var timeoutMs = opts.timeoutMs || 6000;

    if (!file || file.size <= triggerBytes) {
      return Promise.resolve(file);
    }

    return new Promise(function (resolve) {
      var settled = false;
      function done(v) {
        if (!settled) { settled = true; clearTimeout(timer); resolve(v); }
      }
      var timer = setTimeout(function () { done(file); }, timeoutMs);

      readAsDataURL(file).then(function (url) {
        var img = new Image();
        img.onload = function () {
          try {
            var w = img.naturalWidth || img.width;
            var h = img.naturalHeight || img.height;
            if (!w || !h) { return done(file); }
            var longSide = Math.max(w, h);
            var s = longSide > maxSide ? maxSide / longSide : 1;
            var cw = Math.max(1, Math.round(w * s));
            var ch = Math.max(1, Math.round(h * s));

            var cv = document.createElement('canvas');
            cv.width = cw;
            cv.height = ch;
            cv.getContext('2d').drawImage(img, 0, 0, cw, ch);
            var dataUrl = cv.toDataURL('image/jpeg', quality);
            if (!dataUrl || dataUrl.indexOf('data:image/jpeg') !== 0 || dataUrl.length < 5000) {
              return done(file);   // X5 静默失败就是这种表现
            }

            var bin = atob(dataUrl.split(',')[1]);
            var buf = new Uint8Array(bin.length);
            for (var i = 0; i < bin.length; i++) { buf[i] = bin.charCodeAt(i); }
            var blob = new Blob([buf], { type: 'image/jpeg' });
            if (blob.size >= file.size) { return done(file); }  // 没赚到就别换

            blob.name = (file.name || 'photo').replace(/\.[^.]+$/, '') + '.jpg';
            blob.__compressedFrom = file.size;
            done(blob);
          } catch (e) {
            done(file);
          }
        };
        img.onerror = function () { done(file); };
        img.src = url;
      })['catch'](function () { done(file); });
    });
  }

  /* ---------- 取图统一入口 ----------
     返回 {file, kind, converted, error}。调用方只管拿 file 去预览/上传。
     顺序：格式识别 → HEIC 转 JPEG → 超过 1.2MB 才尝试压缩（失败回退原图）。
     服务端仍会按 max-side=1280 再缩放一次，所以前端压缩只是省上传流量，不影响识别精度。 */
  function pickImage(file, opts) {
    opts = opts || {};
    var maxMB = opts.maxMB || 14;
    return Promise.resolve().then(function () {
      if (!file) throw new Error('未选择文件');
      if (file.size > maxMB * 1024 * 1024) {
        throw new Error('图片过大（' + fmtSize(file.size) + '），请拍小一点或调低相机分辨率');
      }
      return sniffKind(file).then(function (kind) {
        if (kind === 'AVIF') throw new Error('暂不支持 AVIF 格式，请改用拍照');
        if (kind !== 'HEIC') return { file: file, kind: kind, converted: '' };
        return convertHeic(file).then(function (f) {
          return { file: f, kind: 'JPEG', converted: 'HEIC→JPEG' };
        });
      });
    }).then(function (r) {
      return compressImage(r.file).then(function (f) {
        if (f === r.file) return r;
        return {
          file: f,
          kind: 'JPEG',
          converted: (r.converted ? r.converted + ' · ' : '') + '已压至 ' + fmtSize(f.size)
        };
      });
    });
  }

  /* ---------- 上传 ----------
     必须容错：请求体超限时容器会直接返回 HTML，JSON 解析会炸，
     如果只看 content-type 就当成成功，页面会白屏。 */
  function postForm(url, fd, timeoutMs) {
    var ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
    var timer = ctrl ? setTimeout(function () { ctrl.abort(); }, timeoutMs || 45000) : null;
    return fetch(url, {
      method: 'POST',
      body: fd,
      cache: 'no-store',
      signal: ctrl ? ctrl.signal : undefined
    }).then(function (resp) {
      if (timer) clearTimeout(timer);
      var ct = resp.headers.get('content-type') || '';
      if (ct.indexOf('json') < 0) {
        return { code: -1, msg: '服务端返回 HTTP ' + resp.status + '（非 JSON，可能是图片超限）' };
      }
      return resp.json()['catch'](function () {
        return { code: -1, msg: '响应解析失败（HTTP ' + resp.status + '）' };
      });
    }, function (err) {
      if (timer) clearTimeout(timer);
      if (err && err.name === 'AbortError') {
        throw new Error('请求超时，请检查手机和电脑是否在同一 WiFi');
      }
      throw new Error('连接中断，请确认手机和电脑在同一 WiFi');
    });
  }

  function getJSON(url) {
    return fetch(url, { cache: 'no-store' }).then(function (r) {
      var ct = r.headers.get('content-type') || '';
      if (ct.indexOf('json') < 0) throw new Error('HTTP ' + r.status);
      return r.json();
    });
  }

  /* ---------- 本地记住操作人，避免每次手输 ---------- */
  function remember(key, val) {
    try {
      if (val === undefined) return localStorage.getItem('face.' + key) || '';
      localStorage.setItem('face.' + key, val);
    } catch (e) { /* 隐私模式下 localStorage 不可用，忽略 */ }
    return val;
  }

  global.FaceUI = {
    toast: toast,
    escapeHtml: escapeHtml,
    fmtSize: fmtSize,
    sniffKind: sniffKind,
    previewImage: previewImage,
    pickImage: pickImage,
    compressImage: compressImage,
    postForm: postForm,
    getJSON: getJSON,
    remember: remember
  };
})(window);
