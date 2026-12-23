/* BabyOnTV 内置二维码生成（严格遵循 ISO/IEC 18004 QR Code Model 2，零依赖 ES5，兼容 Chrome 43+）
 * 支持版本 1–10，纠错级别 L/M，Byte 模式（UTF-8），完整 RS 分块纠错与 8 掩码自动择优。
 */
(function (global) {
  'use strict';

  // GF(256) 指数/对数表（本原多项式 x^8 + x^4 + x^3 + x^2 + 1 = 0x11d）
  var EXP = new Array(512);
  var LOG = new Array(256);
  (function () {
    var x = 1;
    for (var i = 0; i < 255; i++) {
      EXP[i] = x;
      LOG[x] = i;
      x <<= 1;
      if (x & 0x100) x ^= 0x11d;
    }
    for (i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
  })();

  function gmul(a, b) {
    if (a === 0 || b === 0) return 0;
    return EXP[LOG[a] + LOG[b]];
  }

  // ISO/IEC 18004 Table 9: RS 块结构 [count1, total1, data1, count2, total2, data2]
  // 索引 1..10 对应 Version 1..10
  var RS_BLOCKS = {
    L: [
      null,
      [1, 26, 19],
      [1, 44, 34],
      [1, 70, 55],
      [1, 100, 80],
      [1, 134, 108],
      [2, 86, 68],
      [2, 98, 78],
      [2, 121, 97],
      [2, 146, 116],
      [2, 86, 68, 2, 87, 69]
    ],
    M: [
      null,
      [1, 26, 16],
      [1, 44, 28],
      [1, 70, 44],
      [2, 50, 32],
      [2, 67, 43],
      [4, 43, 27],
      [4, 49, 31],
      [2, 60, 38, 2, 61, 39],
      [3, 58, 36, 2, 59, 37],
      [4, 69, 43, 1, 70, 44]
    ]
  };

  // ISO/IEC 18004 Table E.1: 对齐图案中心坐标（Version 1..10）
  var ALIGN_POS = [
    null,
    [],
    [6, 18],
    [6, 22],
    [6, 26],
    [6, 30],
    [6, 34],
    [6, 22, 38],
    [6, 24, 42],
    [6, 26, 46],
    [6, 28, 50]
  ];

  // Version 7..10 的 18-bit 版本信息（ISO/IEC 18004 Annex D）
  var VERSION_INFO = {
    7: 0x07c94,
    8: 0x085bc,
    9: 0x09a99,
    10: 0x0a4d3
  };

  function toUtf8Bytes(str) {
    var out = [];
    for (var i = 0; i < str.length; i++) {
      var c = str.charCodeAt(i);
      if (c < 0x80) out.push(c);
      else if (c < 0x800) {
        out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
      } else if (c >= 0xd800 && c <= 0xdbff && i + 1 < str.length) {
        var c2 = str.charCodeAt(++i);
        var cp = 0x10000 + (((c & 0x3ff) << 10) | (c2 & 0x3ff));
        out.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
      } else {
        out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
      }
    }
    return out;
  }

  function expandBlocks(spec) {
    var list = [];
    for (var i = 0; i < spec.length; i += 3) {
      var count = spec[i], total = spec[i + 1], data = spec[i + 2];
      for (var k = 0; k < count; k++) list.push({ total: total, data: data, ec: total - data });
    }
    return list;
  }

  function chooseVersion(byteLen, level) {
    for (var v = 1; v <= 10; v++) {
      var blocks = expandBlocks(RS_BLOCKS[level][v]);
      var totalData = 0;
      for (var i = 0; i < blocks.length; i++) totalData += blocks[i].data;
      var countBits = v <= 9 ? 8 : 16;
      var neededBits = 4 + countBits + byteLen * 8;
      if (neededBits <= totalData * 8) return v;
    }
    throw new Error('QR data too long');
  }

  function rsGenerator(degree) {
    var poly = [1];
    for (var i = 0; i < degree; i++) {
      var next = new Array(poly.length + 1);
      for (var k = 0; k < next.length; k++) next[k] = 0;
      for (var j = 0; j < poly.length; j++) {
        next[j] ^= poly[j];
        next[j + 1] ^= gmul(poly[j], EXP[i]);
      }
      poly = next;
    }
    return poly;
  }

  function rsRemainder(data, ecLen) {
    var gen = rsGenerator(ecLen);
    var work = data.slice();
    for (var i = 0; i < ecLen; i++) work.push(0);
    for (i = 0; i < data.length; i++) {
      var factor = work[i];
      if (factor !== 0) {
        for (var j = 1; j < gen.length; j++) {
          work[i + j] ^= gmul(gen[j], factor);
        }
      }
    }
    return work.slice(data.length);
  }

  function encodeData(bytes, level) {
    var version = chooseVersion(bytes.length, level);
    var blocks = expandBlocks(RS_BLOCKS[level][version]);
    var totalData = 0;
    for (var i = 0; i < blocks.length; i++) totalData += blocks[i].data;

    var bits = [];
    function pushBits(val, len) {
      for (var b = len - 1; b >= 0; b--) bits.push((val >> b) & 1);
    }

    pushBits(4, 4); // Byte mode indicator (0100)
    pushBits(bytes.length, version <= 9 ? 8 : 16);
    for (i = 0; i < bytes.length; i++) pushBits(bytes[i], 8);

    // Terminator (最多 4 个 0)
    var maxBits = totalData * 8;
    var term = Math.min(4, maxBits - bits.length);
    for (i = 0; i < term; i++) bits.push(0);
    while (bits.length % 8 !== 0) bits.push(0);

    // 填充字节 0xEC / 0x11 交替
    var padIdx = 0;
    while (bits.length < maxBits) {
      pushBits(padIdx % 2 === 0 ? 0xec : 0x11, 8);
      padIdx++;
    }

    var dataCodewords = [];
    for (i = 0; i < totalData; i++) {
      var cw = 0;
      for (var k = 0; k < 8; k++) cw = (cw << 1) | bits[i * 8 + k];
      dataCodewords.push(cw);
    }

    // 分块并计算 RS 纠错码
    var offset = 0;
    var dataBlocks = [], ecBlocks = [];
    var maxDataLen = 0, maxEcLen = 0;
    for (i = 0; i < blocks.length; i++) {
      var d = dataCodewords.slice(offset, offset + blocks[i].data);
      offset += blocks[i].data;
      var ec = rsRemainder(d, blocks[i].ec);
      dataBlocks.push(d);
      ecBlocks.push(ec);
      if (d.length > maxDataLen) maxDataLen = d.length;
      if (ec.length > maxEcLen) maxEcLen = ec.length;
    }

    // 按规范交织
    var interleaved = [];
    for (i = 0; i < maxDataLen; i++) {
      for (var b2 = 0; b2 < dataBlocks.length; b2++) {
        if (i < dataBlocks[b2].length) interleaved.push(dataBlocks[b2][i]);
      }
    }
    for (i = 0; i < maxEcLen; i++) {
      for (b2 = 0; b2 < ecBlocks.length; b2++) {
        if (i < ecBlocks[b2].length) interleaved.push(ecBlocks[b2][i]);
      }
    }
    return { version: version, codewords: interleaved };
  }

  function maskBit(mask, r, c) {
    switch (mask) {
      case 0: return ((r + c) % 2) === 0;
      case 1: return (r % 2) === 0;
      case 2: return (c % 3) === 0;
      case 3: return ((r + c) % 3) === 0;
      case 4: return ((Math.floor(r / 2) + Math.floor(c / 3)) % 2) === 0;
      case 5: return (((r * c) % 2) + ((r * c) % 3)) === 0;
      case 6: return ((((r * c) % 2) + ((r * c) % 3)) % 2) === 0;
      case 7: return ((((r + c) % 2) + ((r * c) % 3)) % 2) === 0;
      default: return false;
    }
  }

  function computeFormatBits(level, mask) {
    // ISO/IEC 18004 Table 12: L=01, M=00
    var ecBits = level === 'L' ? 1 : 0;
    var data = (ecBits << 3) | mask;
    var rem = data;
    for (var i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >> 9) * 0x537);
    return ((data << 10) | rem) ^ 0x5412;
  }

  function buildMatrix(version, level, codewords, mask) {
    var size = version * 4 + 17;
    var modules = new Array(size);
    var isFunc = new Array(size);
    for (var r = 0; r < size; r++) {
      modules[r] = new Array(size);
      isFunc[r] = new Array(size);
      for (var c = 0; c < size; c++) {
        modules[r][c] = false;
        isFunc[r][c] = false;
      }
    }

    function setFunc(row, col, dark) {
      modules[row][col] = !!dark;
      isFunc[row][col] = true;
    }

    // 1. 三个 Finder 图案 + 分隔白边
    function drawFinder(r0, c0) {
      for (var dr = -1; dr <= 7; dr++) {
        for (var dc = -1; dc <= 7; dc++) {
          var rr = r0 + dr, cc = c0 + dc;
          if (rr < 0 || rr >= size || cc < 0 || cc >= size) continue;
          var inBox = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6;
          var ring = Math.max(Math.abs(dr - 3), Math.abs(dc - 3));
          setFunc(rr, cc, inBox && ring !== 2);
        }
      }
    }
    drawFinder(0, 0);
    drawFinder(0, size - 7);
    drawFinder(size - 7, 0);

    // 2. Timing 图案
    for (var i = 8; i < size - 8; i++) {
      setFunc(6, i, i % 2 === 0);
      setFunc(i, 6, i % 2 === 0);
    }

    // 3. Alignment 图案
    var pos = ALIGN_POS[version];
    for (var a = 0; a < pos.length; a++) {
      for (var b = 0; b < pos.length; b++) {
        var ar = pos[a], ac = pos[b];
        if (isFunc[ar][ac]) continue;
        for (var dr2 = -2; dr2 <= 2; dr2++) {
          for (var dc2 = -2; dc2 <= 2; dc2++) {
            setFunc(ar + dr2, ac + dc2, Math.max(Math.abs(dr2), Math.abs(dc2)) !== 1);
          }
        }
      }
    }

    // 4. Format Info（15 bit，高位 bit 14 在左/下起点，低位 bit 0 在上/右终点）
    var fmt = computeFormatBits(level, mask);
    for (i = 0; i <= 5; i++) setFunc(8, i, ((fmt >> (14 - i)) & 1) === 1);
    setFunc(8, 7, ((fmt >> 8) & 1) === 1);
    setFunc(8, 8, ((fmt >> 7) & 1) === 1);
    setFunc(7, 8, ((fmt >> 6) & 1) === 1);
    for (i = 0; i <= 5; i++) setFunc(5 - i, 8, ((fmt >> (5 - i)) & 1) === 1);

    for (i = 0; i <= 6; i++) setFunc(size - 1 - i, 8, ((fmt >> (14 - i)) & 1) === 1);
    for (i = 0; i <= 7; i++) setFunc(8, size - 8 + i, ((fmt >> (7 - i)) & 1) === 1);
    // Dark Module (4*version + 9, 8)
    setFunc(size - 8, 8, true);

    // 5. Version Info (Version >= 7)
    if (version >= 7) {
      var vinfo = VERSION_INFO[version];
      for (i = 0; i < 18; i++) {
        var dark = ((vinfo >> i) & 1) === 1;
        var vr = Math.floor(i / 3);
        var vc = size - 11 + (i % 3);
        setFunc(vr, vc, dark);
        setFunc(vc, vr, dark);
      }
    }

    // 6. 之字形放置数据位 + 应用掩码
    var bitIdx = 0;
    var totalBits = codewords.length * 8;
    var upward = true;
    for (var right = size - 1; right >= 1; right -= 2) {
      if (right === 6) right = 5; // 跳过竖直 Timing 列
      for (var step = 0; step < size; step++) {
        var row = upward ? (size - 1 - step) : step;
        for (var dx = 0; dx < 2; dx++) {
          var col = right - dx;
          if (isFunc[row][col]) continue;
          var bit = false;
          if (bitIdx < totalBits) {
            bit = ((codewords[bitIdx >> 3] >> (7 - (bitIdx & 7))) & 1) === 1;
            bitIdx++;
          }
          if (maskBit(mask, row, col)) bit = !bit;
          modules[row][col] = bit;
        }
      }
      upward = !upward;
    }

    return { size: size, modules: modules };
  }

  function penaltyScore(qr) {
    var s = qr.size, m = qr.modules, score = 0;
    var r, c, run, darkCount = 0;
    // Rule 1: 同色连续 >= 5
    for (r = 0; r < s; r++) {
      run = 1;
      for (c = 1; c < s; c++) {
        if (m[r][c] === m[r][c - 1]) {
          run++;
          if (run === 5) score += 3;
          else if (run > 5) score += 1;
        } else run = 1;
      }
    }
    for (c = 0; c < s; c++) {
      run = 1;
      for (r = 1; r < s; r++) {
        if (m[r][c] === m[r - 1][c]) {
          run++;
          if (run === 5) score += 3;
          else if (run > 5) score += 1;
        } else run = 1;
      }
    }
    // Rule 2: 2x2 同色块
    for (r = 0; r < s - 1; r++) {
      for (c = 0; c < s - 1; c++) {
        var v = m[r][c];
        if (v === m[r][c + 1] && v === m[r + 1][c] && v === m[r + 1][c + 1]) score += 3;
      }
    }
    // Rule 4: 黑白比例
    for (r = 0; r < s; r++) for (c = 0; c < s; c++) if (m[r][c]) darkCount++;
    var pct = Math.abs(Math.floor(darkCount * 100 / (s * s)) - 50);
    score += Math.floor(pct / 5) * 10;
    return score;
  }

  function makeBest(text, level) {
    var bytes = toUtf8Bytes(text);
    var enc = encodeData(bytes, level);
    var best = null, bestScore = 1e9;
    for (var mask = 0; mask < 8; mask++) {
      var cand = buildMatrix(enc.version, level, enc.codewords, mask);
      var sc = penaltyScore(cand);
      if (sc < bestScore) { bestScore = sc; best = cand; }
    }
    return best;
  }

  function renderImgTag(qr, cellSize, margin) {
    var scale = cellSize || 8;
    var m = margin == null ? 4 : margin;
    var total = qr.size + m * 2;
    var px = total * scale;
    if (typeof document !== 'undefined' && document.createElement) {
      var cv = document.createElement('canvas');
      cv.width = px;
      cv.height = px;
      var ctx = cv.getContext('2d');
      ctx.fillStyle = '#ffffff';
      ctx.fillRect(0, 0, px, px);
      ctx.fillStyle = '#000000';
      for (var y = 0; y < qr.size; y++) {
        for (var x = 0; x < qr.size; x++) {
          if (qr.modules[y][x]) ctx.fillRect((x + m) * scale, (y + m) * scale, scale, scale);
        }
      }
      return '<img alt="QR" src="' + cv.toDataURL('image/png') + '" width="' + px + '" height="' + px + '">';
    }
    return '';
  }

  global.qrcode = function (typeNumberHint, levelHint) {
    var level = (levelHint || 'M').toUpperCase();
    if (level !== 'L' && level !== 'M') level = 'M';
    var data = '';
    var built = null;
    var api = {
      addData: function (text) { data = String(text); return api; },
      make: function () { built = makeBest(data, level); return api; },
      getModuleCount: function () { return built ? built.size : 0; },
      isDark: function (row, col) { return built ? !!built.modules[row][col] : false; },
      createImgTag: function (cell, margin) {
        if (!built) built = makeBest(data, level);
        return renderImgTag(built, cell, margin);
      }
    };
    return api;
  };
})(typeof window !== 'undefined' ? window : this);
