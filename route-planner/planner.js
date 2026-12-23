(() => {
  const DATA = window.PLANNER_DATA;
  const STORAGE_KEY = 'aniimo-route-planner-v1';
  const GRID_CELLS = ['左上', '上', '右上', '左', '中', '右', '左下', '下', '右下'];
  const CUSTOM_COLORS = ['#6ef5b8', '#ff9f5a', '#c99eff', '#5cc8ff', '#ff7b89', '#ffe169'];
  const MARKER_META = {
    note: { label: '备注', color: '#79cabe' },
    chest: { label: '宝箱', color: '#dfb65b' },
    danger: { label: '危险', color: '#ff5263' },
    shortcut: { label: '捷径', color: '#9eddf2' },
  };
  const LAYER_DEFS = [
    { key: 'entrance', label: '入口/出口', cats: ['entrance', 'exit'], def: true },
    { key: 'raye', label: '蓬蓬羊(必打)', cats: ['raye_boss'], def: true },
    { key: 'key', label: '钥匙(固定)', cats: ['key_orange'], def: true },
    { key: 'key_random', label: '随机钥匙口', cats: ['key_random'], def: true },
    { key: 'rock', label: '岩球郎', cats: ['rock_boss'], def: true },
    { key: 'chest_gold', label: '金箱', cats: ['chest_gold'], def: true },
    { key: 'chest_glass', label: '琉璃箱', cats: ['chest_glass'], def: true },
    { key: 'egg', label: '蛋巢', cats: ['egg'], def: true },
    { key: 'stellarys', label: '星魔师(随机)', cats: ['stellarys_boss'], def: false },
    { key: 'challenge', label: '挑战', cats: ['challenge'], def: true },
    { key: 'roomBadges', label: '房间标签', cats: [], def: true },
    { key: 'arrows', label: '路线箭头', cats: [], def: true },
  ];

  // State
  let store = loadStore();
  let currentMap = DATA.maps.find(m => m.id === 20071) || DATA.maps[0];
  let activeRouteId = null;
  let mode = 'select'; // select | draw | marker
  let hoverRoomId = null;
  let hoverVertexIdx = -1;
  let dragVertexIdx = -1;
  let hoverMidIdx = -1;
  let isPanning = false;
  let panStart = { x: 0, y: 0, tx: 0, ty: 0 };
  let cursorMap = null;
  let scale = 1, tx = 0, ty = 0;

  const layers = {};
  LAYER_DEFS.forEach(l => { layers[l.key] = l.def; });
  const catVisible = {};
  function syncCatVisible() {
    LAYER_DEFS.forEach(l => l.cats.forEach(c => { catVisible[c] = !!layers[l.key]; }));
  }
  syncCatVisible();

  const imgCache = new Map();
  const iconCache = new Map();
  Object.entries(DATA.icons || {}).forEach(([k, src]) => {
    const im = new Image();
    im.onload = () => render();
    im.src = src;
    iconCache.set(k, im);
  });

  // Elements
  const canvas = document.getElementById('mapCanvas');
  const ctx = canvas.getContext('2d');
  const mapListEl = document.getElementById('mapList');
  const routeListEl = document.getElementById('routeList');
  const roomListEl = document.getElementById('roomList');
  const layerBarEl = document.getElementById('layerBar');
  const batchFilterEl = document.getElementById('batchFilter');
  const dirFilterEl = document.getElementById('dirFilter');
  const hudInfoEl = document.getElementById('hudInfo');
  const markerOptsEl = document.getElementById('markerOpts');
  const markerTypeEl = document.getElementById('markerType');
  const markerTextEl = document.getElementById('markerText');

  function loadStore() {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      if (raw) return JSON.parse(raw);
    } catch (_) {}
    return { customRoutes: {}, customMarkers: {} };
  }
  function saveStore() {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(store));
    } catch (_) {}
  }

  function customRoutesFor(mid) {
    if (!store.customRoutes[mid]) store.customRoutes[mid] = [];
    return store.customRoutes[mid];
  }
  function customMarkersFor(mid) {
    if (!store.customMarkers[mid]) store.customMarkers[mid] = [];
    return store.customMarkers[mid];
  }
  function allRoutesFor(mapObj) {
    return [...mapObj.autoRoutes, ...customRoutesFor(mapObj.id)];
  }
  function activeRoute() {
    return allRoutesFor(currentMap).find(r => r.id === activeRouteId) || currentMap.autoRoutes[0];
  }
  function isEditableRoute(r) {
    return r && !r.isAuto;
  }

  function getMapImage(mapObj) {
    let im = imgCache.get(mapObj.id);
    if (!im) {
      im = new Image();
      im.onload = () => { if (currentMap.id === mapObj.id) { fit(); render(); } };
      im.src = mapObj.image;
      imgCache.set(mapObj.id, im);
    }
    return im;
  }

  function resizeCanvas() {
    const rect = canvas.parentElement.getBoundingClientRect();
    const dpr = window.devicePixelRatio || 1;
    canvas.width = Math.max(1, Math.round(rect.width * dpr));
    canvas.height = Math.max(1, Math.round(rect.height * dpr));
    canvas.style.width = rect.width + 'px';
    canvas.style.height = rect.height + 'px';
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  }

  function fit() {
    const rect = canvas.parentElement.getBoundingClientRect();
    const [bx0, by0, bx1, by1] = currentMap.bounds;
    const pad = 48;
    scale = Math.max(0.05, Math.min((rect.width - pad) / (bx1 - bx0), (rect.height - pad) / (by1 - by0)));
    tx = (rect.width - (bx0 + bx1) * scale) / 2;
    ty = (rect.height - (by0 + by1) * scale) / 2;
    render();
  }

  function toScreen(px, py) { return [px * scale + tx, py * scale + ty]; }
  function toMap(sx, sy) { return [(sx - tx) / scale, (sy - ty) / scale]; }

  function polyDistance(pts) {
    let total = 0;
    for (let i = 1; i < pts.length; i++) {
      total += Math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1]);
    }
    return Math.round(total);
  }

  function drawRoute(route) {
    if (!route || !route.points || route.points.length < 2) return;
    ctx.save();
    ctx.lineJoin = 'round';
    ctx.lineCap = 'round';
    ctx.beginPath();
    route.points.forEach(([px, py], i) => {
      const [x, y] = toScreen(px, py);
      i ? ctx.lineTo(x, y) : ctx.moveTo(x, y);
    });
    ctx.strokeStyle = 'rgba(10, 26, 34, 0.88)';
    ctx.lineWidth = 6;
    ctx.stroke();
    ctx.strokeStyle = route.color || '#4de8f5';
    ctx.lineWidth = 2.8;
    ctx.stroke();

    if (layers.arrows) {
      let until = 44;
      ctx.strokeStyle = '#ffffff';
      ctx.lineWidth = 1.8;
      for (let i = 1; i < route.points.length; i++) {
        const [ax, ay] = toScreen(route.points[i - 1][0], route.points[i - 1][1]);
        const [bx, by] = toScreen(route.points[i][0], route.points[i][1]);
        const len = Math.hypot(bx - ax, by - ay);
        if (len < 1) continue;
        const ux = (bx - ax) / len, uy = (by - ay) / len;
        while (until < len) {
          const cx = ax + ux * until, cy = ay + uy * until;
          const px = -uy, py = ux;
          ctx.beginPath();
          ctx.moveTo(cx - ux * 6 + px * 4, cy - uy * 6 + py * 4);
          ctx.lineTo(cx, cy);
          ctx.lineTo(cx - ux * 6 - px * 4, cy - uy * 6 - py * 4);
          ctx.stroke();
          until += 76;
        }
        until -= len;
      }
    }

    // Editable vertices & midpoint insert hints
    if (isEditableRoute(route)) {
      if (mode === 'select') {
        for (let i = 1; i < route.points.length; i++) {
          const mx = (route.points[i - 1][0] + route.points[i][0]) / 2;
          const my = (route.points[i - 1][1] + route.points[i][1]) / 2;
          const [sx, sy] = toScreen(mx, my);
          ctx.beginPath();
          ctx.arc(sx, sy, hoverMidIdx === i ? 6 : 3.5, 0, Math.PI * 2);
          ctx.fillStyle = hoverMidIdx === i ? '#79cabe' : 'rgba(121,202,190,0.45)';
          ctx.fill();
        }
      }
      route.points.forEach(([px, py], i) => {
        const [sx, sy] = toScreen(px, py);
        const r = (i === hoverVertexIdx || i === dragVertexIdx) ? 7 : 4.5;
        ctx.beginPath();
        ctx.arc(sx, sy, r, 0, Math.PI * 2);
        ctx.fillStyle = i === 0 ? '#4df5b8' : (i === route.points.length - 1 ? '#ff7b89' : '#102630');
        ctx.fill();
        ctx.lineWidth = 2;
        ctx.strokeStyle = route.color || '#79cabe';
        ctx.stroke();
      });
    }

    // Rubber-band preview when drawing
    if (isEditableRoute(route) && mode === 'draw' && cursorMap && route.points.length > 0) {
      const [ax, ay] = toScreen(route.points[route.points.length - 1][0], route.points[route.points.length - 1][1]);
      const [bx, by] = toScreen(cursorMap[0], cursorMap[1]);
      ctx.setLineDash([6, 4]);
      ctx.strokeStyle = '#79cabe';
      ctx.lineWidth = 2;
      ctx.beginPath();
      ctx.moveTo(ax, ay);
      ctx.lineTo(bx, by);
      ctx.stroke();
      ctx.setLineDash([]);
    }
    ctx.restore();
  }

  function render() {
    const rect = canvas.parentElement.getBoundingClientRect();
    ctx.clearRect(0, 0, rect.width, rect.height);

    const img = getMapImage(currentMap);
    if (img.complete && img.naturalWidth > 0) {
      ctx.drawImage(img, tx, ty, currentMap.size[0] * scale, currentMap.size[1] * scale);
    }

    const route = activeRoute();
    drawRoute(route);

    // Pins
    for (const p of currentMap.pins) {
      if (!catVisible[p.cat]) continue;
      const [x, y] = toScreen(p.x, p.y);
      const isMajor = p.cat === 'entrance' || p.cat === 'exit' || p.cat === 'egg' || p.cat.includes('boss');
      const sz = isMajor ? 22 : 16;
      if (x < -sz || y < -sz || x > rect.width + sz || y > rect.height + sz) continue;
      const icon = iconCache.get(p.cat);
      if (icon && icon.complete && icon.naturalWidth > 0) {
        const ratio = Math.min(sz / icon.naturalWidth, sz / icon.naturalHeight);
        const w = icon.naturalWidth * ratio, h = icon.naturalHeight * ratio;
        ctx.drawImage(icon, x - w / 2, y - h / 2, w, h);
      }
      if (p.cat === 'chest_gold' || p.cat === 'chest_glass') {
        ctx.beginPath();
        ctx.arc(x, y, sz / 2 + 1, 0, Math.PI * 2);
        ctx.strokeStyle = p.cat === 'chest_gold' ? '#dfb65b' : '#9eddf2';
        ctx.lineWidth = 1.2;
        ctx.stroke();
      }
      if (p.cat === 'raye_boss') {
        ctx.beginPath();
        ctx.arc(x, y, sz / 2 + 2.5, 0, Math.PI * 2);
        ctx.strokeStyle = '#ff5263';
        ctx.lineWidth = 2;
        ctx.stroke();
      } else if (p.cat === 'rock_boss') {
        ctx.beginPath();
        ctx.arc(x, y, sz / 2 + 2, 0, Math.PI * 2);
        ctx.strokeStyle = '#d8a86a';
        ctx.lineWidth = 1.6;
        ctx.stroke();
      } else if (p.cat === 'stellarys_boss') {
        ctx.beginPath();
        ctx.arc(x, y, sz / 2 + 2, 0, Math.PI * 2);
        ctx.strokeStyle = '#c99eff';
        ctx.lineWidth = 1.3;
        ctx.stroke();
      }
    }

    // Room hover & priority badges
    if (layers.roomBadges || hoverRoomId !== null) {
      ctx.save();
      ctx.font = 'bold 10px "Segoe UI", sans-serif';
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      for (const r of currentMap.rooms) {
        const isHover = r.roomId === hoverRoomId;
        if (!layers.roomBadges && !isHover) continue;
        if (r.kind !== 'raye' && r.kind !== 'key' && r.kind !== 'rock' && (r.lootScore || 0) < 0.6 && !isHover) continue;
        const [x, y] = toScreen(r.pixel[0], r.pixel[1]);
        const bg = r.bestGlass !== undefined ? r.bestGlass : r.glass;
        const bm = r.bestGold !== undefined ? r.bestGold : r.gold;
        const txt = r.kind === 'raye' ? '蓬蓬羊'
          : (r.kind === 'key' ? (isHover ? '钥匙(1琉2金)' : '钥匙')
          : (r.kind === 'rock' ? '岩球郎'
          : `${r.isTide ? '退潮' : ''}≤${bg ? bg + '琉' : ''}${bm}金`));
        const w = ctx.measureText(txt).width + 8;
        ctx.fillStyle = isHover ? '#dfb65b'
          : (r.kind === 'raye' ? 'rgba(92,24,36,0.92)'
          : (r.kind === 'key' ? 'rgba(84,56,16,0.92)'
          : (r.kind === 'rock' ? 'rgba(62,48,29,0.9)' : 'rgba(16,44,56,0.88)')));
        ctx.strokeStyle = isHover ? '#fff'
          : (r.kind === 'raye' ? '#ff6b7a'
          : (r.kind === 'key' ? '#ffcb7c'
          : (r.kind === 'rock' ? '#d8a86a' : '#79cabe')));
        ctx.lineWidth = isHover ? 2 : 1;
        ctx.beginPath();
        ctx.roundRect(x - w / 2, y - 24, w, 16, 4);
        ctx.fill();
        ctx.stroke();
        ctx.fillStyle = isHover ? '#102630' : '#fff';
        ctx.fillText(txt, x, y - 16);
      }
      ctx.restore();
    }

    // Auto route stop sequence numbers
    if (route && route.isAuto && route.stops) {
      ctx.save();
      ctx.font = 'bold 11px "Segoe UI", sans-serif';
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      route.stops.forEach((s, idx) => {
        const [x, y] = toScreen(s.pixel[0], s.pixel[1]);
        ctx.beginPath();
        ctx.arc(x + 12, y - 12, 10, 0, Math.PI * 2);
        ctx.fillStyle = '#102630';
        ctx.fill();
        ctx.strokeStyle = route.color || '#79cabe';
        ctx.lineWidth = 1.8;
        ctx.stroke();
        ctx.fillStyle = '#fff';
        ctx.fillText(String(idx + 1), x + 12, y - 12);
      });
      ctx.restore();
    }

    // Custom markers
    const markers = customMarkersFor(currentMap.id);
    ctx.save();
    ctx.font = 'bold 11px "Segoe UI", sans-serif';
    ctx.textAlign = 'center';
    for (const m of markers) {
      const meta = MARKER_META[m.type] || MARKER_META.note;
      const [x, y] = toScreen(m.x, m.y);
      ctx.beginPath();
      ctx.arc(x, y, 7, 0, Math.PI * 2);
      ctx.fillStyle = meta.color;
      ctx.fill();
      ctx.lineWidth = 2;
      ctx.strokeStyle = '#102630';
      ctx.stroke();
      const label = m.label || meta.label;
      ctx.fillStyle = 'rgba(16,38,48,0.88)';
      const tw = ctx.measureText(label).width + 8;
      ctx.fillRect(x - tw / 2, y + 9, tw, 15);
      ctx.fillStyle = meta.color;
      ctx.fillText(label, x, y + 20);
    }
    ctx.restore();

    // HUD
    if (route) {
      const dist = route.isAuto ? route.distancePixels : polyDistance(route.points || []);
      const tag = route.isAuto ? '（只读自动路线，点「复制编辑」即可手动修改）' : '（自定义可编辑）';
      hudInfoEl.innerHTML =
        `<b>地宫 ${currentMap.id} [${currentMap.batch || (currentMap.isS2 ? 'S2' : 'S1')}]</b> · 入口${GRID_CELLS[currentMap.entranceCell ?? 4]}<br>` +
        `当前路线：<b>${route.name}</b> ${tag}<br>` +
        `总长度：<b>${dist}px</b> · 节点数：<b>${(route.points || []).length}</b>`;
    }
  }

  function renderMapList() {
    const batch = batchFilterEl ? batchFilterEl.value : 'all';
    const dir = Number(dirFilterEl.value);
    mapListEl.innerHTML = '';
    for (const m of DATA.maps) {
      if (batch !== 'all' && m.batch !== batch) continue;
      if (dir >= 0 && m.entranceCell !== dir) continue;
      const rayeCnt = m.rooms.filter(r => r.raye > 0).length;
      const rockCnt = m.rooms.filter(r => r.rock > 0).length;
      const keyCnt = m.rooms.filter(r => r.keys > 0).length;
      const customCnt = customRoutesFor(m.id).length;
      const tagCls = m.batch === 'S2' ? 's2' : (m.batch === 'S1岩' ? 's1rock' : 's1early');
      const metaParts = [];
      if (rayeCnt) metaParts.push('羊' + rayeCnt);
      if (keyCnt) metaParts.push('钥' + keyCnt);
      if (rockCnt) metaParts.push('岩' + rockCnt);
      if (customCnt) metaParts.push('自' + customCnt);
      const el = document.createElement('div');
      el.className = 'map-item' + (m.id === currentMap.id ? ' active' : '');
      el.innerHTML =
        `<span>${m.id}<span class="map-tag ${tagCls}">${m.batch}</span> · ${GRID_CELLS[m.entranceCell ?? 4]}</span>` +
        `<span class="map-meta">${metaParts.join(' ')}</span>`;
      el.onclick = () => selectMap(m.id);
      mapListEl.appendChild(el);
    }
  }

  function renderRouteList() {
    routeListEl.innerHTML = '';
    for (const r of allRoutesFor(currentMap)) {
      const el = document.createElement('div');
      el.className = 'route-card' + (r.id === activeRouteId ? ' active' : '');
      const dist = r.isAuto ? r.distancePixels : polyDistance(r.points || []);
      const stats = r.isAuto
        ? `长${dist}px · 羊:${r.rayeRooms || 0} 钥:${r.keyRooms || 0}${r.rockRooms ? ' 岩:' + r.rockRooms : ''} 均金:${r.expGold ?? 0} 均琉:${r.expGlass ?? 0}`
        : `自定义 · 长${dist}px · ${(r.points || []).length}点`;
      el.innerHTML =
        `<div class="route-head">` +
          `<div class="route-name"><span class="route-dot" style="background:${r.color || '#79cabe'}"></span>${r.name}</div>` +
          (r.isAuto ? '' : `<button class="route-del" data-del="${r.id}">删除</button>`) +
        `</div>` +
        `<div class="route-stats">${stats}</div>`;
      el.onclick = (e) => {
        if (e.target.dataset.del) {
          e.stopPropagation();
          const list = customRoutesFor(currentMap.id);
          const idx = list.findIndex(x => x.id === e.target.dataset.del);
          if (idx >= 0) list.splice(idx, 1);
          if (activeRouteId === e.target.dataset.del) activeRouteId = currentMap.autoRoutes[0].id;
          saveStore();
          renderMapList();
          renderRouteList();
          render();
          return;
        }
        activeRouteId = r.id;
        renderRouteList();
        render();
      };
      routeListEl.appendChild(el);
    }
  }

  function renderRoomList() {
    roomListEl.innerHTML = '';
    const note = document.createElement('div');
    note.className = 'room-note';
    note.textContent = '混沌普通房按组合刷新：G6 10% / G5 20% / G4 15% / 低档 55%，钥匙房固定 1琉+2金+2紫';
    roomListEl.appendChild(note);

    for (const r of currentMap.rooms) {
      if (r.kind === 'egg' && r.gold === 0 && r.glass === 0) continue;
      const el = document.createElement('div');
      el.className = 'room-item';
      const badgeTxt = r.kind === 'raye' ? '蓬蓬羊' : (r.kind === 'key' ? '钥匙' : (r.kind === 'rock' ? '岩球郎' : '宝箱'));
      let rightTxt = r.lootNote || '';
      if (r.kind === 'chest') {
        const bg = r.bestGlass !== undefined ? r.bestGlass : r.glass;
        const bm = r.bestGold !== undefined ? r.bestGold : r.gold;
        rightTxt = `${r.isTide ? '退潮 · ' : ''}最高${bg ? bg + '琉+' : ''}${bm}金 (均${r.expGold ?? 0}金)`;
      }
      if (!r.reachable) rightTxt += ' · 不可达';

      let presetHtml = '';
      if (r.kind === 'chest' && Array.isArray(r.presets) && r.presets.length > 0) {
        const parts = r.presets.map(p => {
          const loot = [];
          if (p.glass) loot.push(`${p.glass}琉`);
          if (p.gold) loot.push(`${p.gold}金`);
          if (p.purple) loot.push(`${p.purple}紫`);
          return `${p.tier}(${p.prob}%):${loot.join('+')}`;
        });
        parts.push('低档55%');
        presetHtml = `<div class="room-presets">${parts.join(' · ')}</div>`;
      }

      el.innerHTML =
        `<div class="room-row">` +
          `<span><span class="room-badge ${r.kind}">${badgeTxt}</span>${r.label}</span>` +
          `<span class="map-meta">${rightTxt}</span>` +
        `</div>` + presetHtml;
      el.onmouseenter = () => { hoverRoomId = r.roomId; render(); };
      el.onmouseleave = () => { hoverRoomId = null; render(); };
      el.onclick = () => {
        const route = ensureEditableRoute();
        route.points.push([r.pixel[0], r.pixel[1]]);
        saveStore();
        renderRouteList();
        render();
      };
      roomListEl.appendChild(el);
    }
  }

  function renderLayerBar() {
    layerBarEl.innerHTML = '';
    LAYER_DEFS.forEach(def => {
      const lbl = document.createElement('label');
      lbl.className = 'layer-toggle' + (layers[def.key] ? ' on' : '');
      const cb = document.createElement('input');
      cb.type = 'checkbox';
      cb.checked = !!layers[def.key];
      cb.onchange = () => {
        layers[def.key] = cb.checked;
        lbl.className = 'layer-toggle' + (cb.checked ? ' on' : '');
        syncCatVisible();
        render();
      };
      lbl.appendChild(cb);
      lbl.appendChild(document.createTextNode(def.label));
      layerBarEl.appendChild(lbl);
    });
  }

  function ensureEditableRoute() {
    let r = activeRoute();
    if (!isEditableRoute(r)) {
      r = cloneRoute(r);
    }
    return r;
  }

  function cloneRoute(src) {
    const list = customRoutesFor(currentMap.id);
    const id = 'custom_' + Date.now();
    const color = CUSTOM_COLORS[list.length % CUSTOM_COLORS.length];
    const copy = {
      id,
      name: `自定义${list.length + 1}（自 ${src.name.slice(0, 6)}）`,
      color,
      isAuto: false,
      points: (src.points || []).map(p => [p[0], p[1]]),
    };
    list.push(copy);
    activeRouteId = id;
    saveStore();
    renderMapList();
    renderRouteList();
    render();
    return copy;
  }

  function createEmptyRoute() {
    const list = customRoutesFor(currentMap.id);
    const id = 'custom_' + Date.now();
    const color = CUSTOM_COLORS[list.length % CUSTOM_COLORS.length];
    const r = { id, name: `手工路线 ${list.length + 1}`, color, isAuto: false, points: [] };
    list.push(r);
    activeRouteId = id;
    setMode('draw');
    saveStore();
    renderMapList();
    renderRouteList();
    render();
    return r;
  }

  function setMode(next) {
    mode = next;
    document.querySelectorAll('.tool-btn[data-mode]').forEach(b => {
      b.classList.toggle('active', b.dataset.mode === mode);
    });
    canvas.className = mode === 'select' ? '' : `mode-${mode}`;
    markerOptsEl.hidden = mode !== 'marker';
    render();
  }

  function selectMap(mid) {
    currentMap = DATA.maps.find(m => m.id === mid) || DATA.maps[0];
    activeRouteId = currentMap.autoRoutes[0].id;
    hoverRoomId = null;
    hoverVertexIdx = -1;
    dragVertexIdx = -1;
    hoverMidIdx = -1;
    renderMapList();
    renderRouteList();
    renderRoomList();
    fit();
  }

  function findVertex(sx, sy, route) {
    if (!isEditableRoute(route)) return -1;
    for (let i = 0; i < route.points.length; i++) {
      const [vx, vy] = toScreen(route.points[i][0], route.points[i][1]);
      if (Math.hypot(vx - sx, vy - sy) <= 9) return i;
    }
    return -1;
  }

  function findMidpoint(sx, sy, route) {
    if (!isEditableRoute(route)) return -1;
    for (let i = 1; i < route.points.length; i++) {
      const mx = (route.points[i - 1][0] + route.points[i][0]) / 2;
      const my = (route.points[i - 1][1] + route.points[i][1]) / 2;
      const [vx, vy] = toScreen(mx, my);
      if (Math.hypot(vx - sx, vy - sy) <= 8) return i;
    }
    return -1;
  }

  function findMarker(sx, sy) {
    const markers = customMarkersFor(currentMap.id);
    for (let i = 0; i < markers.length; i++) {
      const [mx, my] = toScreen(markers[i].x, markers[i].y);
      if (Math.hypot(mx - sx, my - sy) <= 10) return i;
    }
    return -1;
  }

  // Events
  canvas.addEventListener('contextmenu', e => e.preventDefault());
  canvas.addEventListener('wheel', e => {
    e.preventDefault();
    const rect = canvas.getBoundingClientRect();
    const mx = e.clientX - rect.left, my = e.clientY - rect.top;
    const factor = e.deltaY < 0 ? 1.15 : 1 / 1.15;
    const next = Math.max(0.15, Math.min(8, scale * factor));
    tx = mx - (mx - tx) * next / scale;
    ty = my - (my - ty) * next / scale;
    scale = next;
    render();
  }, { passive: false });

  canvas.addEventListener('mousedown', e => {
    const rect = canvas.getBoundingClientRect();
    const sx = e.clientX - rect.left, sy = e.clientY - rect.top;
    const route = activeRoute();

    if (e.button === 1 || e.button === 2) {
      if (e.button === 2 && mode === 'select' && isEditableRoute(route)) {
        const vi = findVertex(sx, sy, route);
        if (vi >= 0) {
          route.points.splice(vi, 1);
          saveStore();
          renderRouteList();
          render();
          return;
        }
        const mi = findMarker(sx, sy);
        if (mi >= 0) {
          customMarkersFor(currentMap.id).splice(mi, 1);
          saveStore();
          render();
          return;
        }
      }
      isPanning = true;
      panStart = { x: e.clientX, y: e.clientY, tx, ty };
      canvas.classList.add('dragging');
      return;
    }

    if (mode === 'draw') {
      const target = ensureEditableRoute();
      const [px, py] = toMap(sx, sy);
      target.points.push([Math.round(px * 10) / 10, Math.round(py * 10) / 10]);
      saveStore();
      renderRouteList();
      render();
      return;
    }

    if (mode === 'marker') {
      const [px, py] = toMap(sx, sy);
      const type = markerTypeEl.value;
      const label = markerTextEl.value.trim();
      customMarkersFor(currentMap.id).push({
        id: 'm_' + Date.now(),
        type,
        label: label || (MARKER_META[type]?.label || '备注'),
        x: Math.round(px * 10) / 10,
        y: Math.round(py * 10) / 10,
      });
      saveStore();
      render();
      return;
    }

    // select mode
    if (isEditableRoute(route)) {
      const vi = findVertex(sx, sy, route);
      if (vi >= 0) {
        dragVertexIdx = vi;
        return;
      }
      const midIdx = findMidpoint(sx, sy, route);
      if (midIdx >= 0) {
        const [px, py] = toMap(sx, sy);
        route.points.splice(midIdx, 0, [Math.round(px * 10) / 10, Math.round(py * 10) / 10]);
        dragVertexIdx = midIdx;
        saveStore();
        renderRouteList();
        render();
        return;
      }
    }
    isPanning = true;
    panStart = { x: e.clientX, y: e.clientY, tx, ty };
    canvas.classList.add('dragging');
  });

  window.addEventListener('mousemove', e => {
    const rect = canvas.getBoundingClientRect();
    const sx = e.clientX - rect.left, sy = e.clientY - rect.top;
    cursorMap = toMap(sx, sy);

    if (isPanning) {
      tx = panStart.tx + (e.clientX - panStart.x);
      ty = panStart.ty + (e.clientY - panStart.y);
      render();
      return;
    }
    if (dragVertexIdx >= 0) {
      const route = activeRoute();
      if (isEditableRoute(route) && route.points[dragVertexIdx]) {
        route.points[dragVertexIdx] = [Math.round(cursorMap[0] * 10) / 10, Math.round(cursorMap[1] * 10) / 10];
        render();
      }
      return;
    }
    if (mode === 'select') {
      const route = activeRoute();
      const nv = findVertex(sx, sy, route);
      const nm = nv < 0 ? findMidpoint(sx, sy, route) : -1;
      if (nv !== hoverVertexIdx || nm !== hoverMidIdx) {
        hoverVertexIdx = nv;
        hoverMidIdx = nm;
        render();
      }
    } else if (mode === 'draw') {
      render();
    }
  });

  window.addEventListener('mouseup', () => {
    if (dragVertexIdx >= 0) {
      dragVertexIdx = -1;
      saveStore();
      renderRouteList();
      render();
    }
    isPanning = false;
    canvas.classList.remove('dragging');
  });

  window.addEventListener('keydown', e => {
    if (e.target.tagName === 'INPUT') return;
    if (e.key === 'Escape' || e.key === 'Enter') setMode('select');
    if (e.key === 'Backspace' || (e.ctrlKey && e.key.toLowerCase() === 'z')) {
      const r = activeRoute();
      if (isEditableRoute(r) && r.points.length > 0) {
        r.points.pop();
        saveStore();
        renderRouteList();
        render();
      }
    }
  });

  window.addEventListener('resize', () => { resizeCanvas(); render(); });

  // Toolbar bindings
  if (batchFilterEl) batchFilterEl.onchange = renderMapList;
  dirFilterEl.onchange = renderMapList;
  document.querySelectorAll('.tool-btn[data-mode]').forEach(b => {
    b.onclick = () => setMode(b.dataset.mode);
  });
  document.getElementById('btnFit').onclick = fit;
  document.getElementById('btnNewRoute').onclick = createEmptyRoute;
  document.getElementById('btnCloneRoute').onclick = () => cloneRoute(activeRoute());
  document.getElementById('btnUndo').onclick = () => {
    const r = activeRoute();
    if (!isEditableRoute(r)) return;
    r.points.pop();
    saveStore();
    renderRouteList();
    render();
  };
  document.getElementById('btnResetMap').onclick = () => {
    if (!confirm(`确定清空地宫 ${currentMap.id} 的所有自定义路线和标点吗？`)) return;
    store.customRoutes[currentMap.id] = [];
    store.customMarkers[currentMap.id] = [];
    activeRouteId = currentMap.autoRoutes[0].id;
    saveStore();
    renderMapList();
    renderRouteList();
    render();
  };
  document.getElementById('btnExport').onclick = () => {
    const out = {
      version: 1,
      exportedAt: new Date().toISOString(),
      customRoutes: store.customRoutes,
      customMarkers: store.customMarkers,
    };
    const blob = new Blob([JSON.stringify(out, null, 2)], { type: 'application/json' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = 'custom-routes.json';
    a.click();
    URL.revokeObjectURL(a.href);
  };
  document.getElementById('importFile').onchange = e => {
    const file = e.target.files?.[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      try {
        const parsed = JSON.parse(String(reader.result));
        if (parsed.customRoutes) store.customRoutes = parsed.customRoutes;
        if (parsed.customMarkers) store.customMarkers = parsed.customMarkers;
        saveStore();
        renderMapList();
        renderRouteList();
        render();
        alert('导入成功！');
      } catch (err) {
        alert('JSON 格式无效：' + err.message);
      }
    };
    reader.readAsText(file);
    e.target.value = '';
  };

  // Boot
  resizeCanvas();
  renderLayerBar();
  selectMap(currentMap.id);
})();
