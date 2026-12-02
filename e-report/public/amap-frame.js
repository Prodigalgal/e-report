(() => {
    const container = document.getElementById('map');
    let port;
    let map;
    let markerUpdate;
    let overlays = [];
    let picking = false;
    let selectedPoint;
    let selectedMarker;

    function renderMarkers() {
        if (!map || !markerUpdate) return;
        const { points, revision, fitToMarkers } = markerUpdate;
        map.remove(overlays);
        const { AMap } = window;
        overlays = points.map(({ longitude, latitude, color, zIndex, stale, title }, index) => {
            const content = document.createElement('div');
            Object.assign(content.style, {
                width: '16px',
                height: '16px',
                borderRadius: '50%',
                background: color || '#1976d2',
                border: '2px solid #fff',
                boxShadow: '0 0 0 2px rgba(0,0,0,0.16)',
                cursor: 'pointer',
                opacity: stale ? '0.55' : '',
            });
            if (title) content.title = title;
            const overlay = new AMap.Marker({
                position: [longitude, latitude],
                content,
                offset: new AMap.Pixel(-8, -8),
                zIndex: zIndex || 100,
            });
            overlay.on('click', () => port.postMessage({ type: 'marker-click', revision, index }));
            return overlay;
        });
        map.add(overlays);
        if (fitToMarkers && overlays.length) {
            map.setFitView(overlays, false, [60, 60, 60, 60], 16);
        }
    }

    function reportPoint({ lnglat }) {
        const longitude = lnglat.getLng();
        const latitude = lnglat.getLat();
        showSelectedPoint(longitude, latitude);
        port.postMessage({ type: 'point-selected', longitude, latitude });
    }

    function showSelectedPoint(longitude, latitude) {
        if (selectedMarker && selectedPoint[0] === longitude && selectedPoint[1] === latitude) return;
        selectedPoint = [longitude, latitude];
        if (!map) return;
        if (selectedMarker) {
            selectedMarker.setPosition(selectedPoint);
        } else {
            selectedMarker = new window.AMap.Marker({
                position: selectedPoint,
                draggable: true,
                cursor: 'move',
                zIndex: 200,
            });
            selectedMarker.on('dragend', reportPoint);
            map.add(selectedMarker);
        }
        map.setCenter(selectedPoint);
    }

    function initializeMap({ jsApiKey, securityJsCode }) {
        const onError = () => port.postMessage({ type: 'error' });
        window._AMapSecurityConfig = securityJsCode ? { securityJsCode } : {};
        const script = document.createElement('script');
        script.src = `https://webapi.amap.com/maps?v=2.0&key=${encodeURIComponent(jsApiKey)}`;
        script.onerror = onError;
        script.onload = () => {
            try {
                const options = { zoom: 11, viewMode: '2D', resizeEnable: false };
                if (picking) {
                    options.zoom = 13;
                    options.center = selectedPoint || [117.647, 24.513];
                }
                map = new window.AMap.Map(container, options);
                map.on('complete', () => port.postMessage({ type: 'ready' }));
                // 在沙箱文档内监听尺寸，避免依赖 SDK 的子窗口尺寸监听。
                const resizeObserver = new ResizeObserver(() => {
                    const size = map.getSize();
                    if (size.width !== container.clientWidth || size.height !== container.clientHeight) map.resize();
                });
                resizeObserver.observe(container);
                if (picking) {
                    map.on('click', reportPoint);
                    if (selectedPoint) showSelectedPoint(...selectedPoint);
                } else {
                    renderMarkers();
                }
            } catch {
                onError();
            }
        };
        document.head.appendChild(script);
    }

    window.addEventListener('message', (event) => {
        if (port || event.source !== window.parent || event.origin !== window.location.origin
            || event.data?.type !== 'ereport-amap-connect' || event.ports.length !== 1) return;
        [port] = event.ports;
        port.onmessage = ({ data }) => {
            if (data?.type === 'initialize') {
                picking = data.picking === true;
                initializeMap(data);
            } else if (!picking && data?.type === 'markers') {
                markerUpdate = data;
                renderMarkers();
            } else if (picking && data?.type === 'set-point') {
                showSelectedPoint(data.longitude, data.latitude);
            }
        };
    });
})();
