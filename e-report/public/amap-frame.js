(() => {
    const container = document.getElementById('map');
    let port;
    let map;
    let markerUpdate;
    let overlays = [];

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

    function initializeMap({ jsApiKey, securityJsCode }) {
        const onError = () => port.postMessage({ type: 'error' });
        window._AMapSecurityConfig = securityJsCode ? { securityJsCode } : {};
        const script = document.createElement('script');
        script.src = `https://webapi.amap.com/maps?v=2.0&key=${encodeURIComponent(jsApiKey)}`;
        script.onerror = onError;
        script.onload = () => {
            try {
                map = new window.AMap.Map(container, { zoom: 11, viewMode: '2D', resizeEnable: false });
                map.on('complete', () => port.postMessage({ type: 'ready' }));
                // 在沙箱文档内监听尺寸，避免依赖 SDK 的子窗口尺寸监听。
                const resizeObserver = new ResizeObserver(() => {
                    const size = map.getSize();
                    if (size.width !== container.clientWidth || size.height !== container.clientHeight) map.resize();
                });
                resizeObserver.observe(container);
                renderMarkers();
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
                initializeMap(data);
            } else if (data?.type === 'markers') {
                markerUpdate = data;
                renderMarkers();
            }
        };
    });
})();
