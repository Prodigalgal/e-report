import React, { useEffect, useRef, useState } from 'react';
import { Alert, Box, Button, CircularProgress, Stack, Typography } from '@mui/material';

function AmapMapFrame({ jsApiKey, securityJsCode, markers, fitToMarkers, onMarkerClick, onPointSelect, selectedPoint, onRetry }) {
    const [port, setPort] = useState(null);
    const [ready, setReady] = useState(false);
    const [error, setError] = useState('');
    const visibleMarkers = useRef({ revision: 0, items: [] });
    const picking = Boolean(onPointSelect);

    useEffect(() => {
        if (ready || error) return undefined;
        const timeout = window.setTimeout(() => setError('地图底图加载超时。'), 25000);
        return () => window.clearTimeout(timeout);
    }, [ready, error]);

    useEffect(() => {
        if (!port) return undefined;
        return () => port.close();
    }, [port]);

    useEffect(() => {
        if (!port) return undefined;
        port.onmessage = ({ data }) => {
            if (data?.type === 'ready') {
                setReady(true);
                setError('');
            } else if (data?.type === 'error') {
                setReady(false);
                setError('地图底图加载失败，请检查网络后重试。');
            } else if (data?.type === 'marker-click' && data.revision === visibleMarkers.current.revision) {
                const item = visibleMarkers.current.items[data.index];
                if (item) onMarkerClick?.(item);
            } else if (data?.type === 'point-selected' && onPointSelect) {
                const { longitude, latitude } = data;
                if (Number.isFinite(longitude) && Math.abs(longitude) <= 180
                    && Number.isFinite(latitude) && Math.abs(latitude) <= 90) {
                    onPointSelect(longitude, latitude);
                }
            }
        };
        return () => { port.onmessage = null; };
    }, [port, onMarkerClick, onPointSelect]);

    useEffect(() => {
        if (!port || picking) return;
        const items = markers.filter(({ longitude, latitude }) => (
            Number.isFinite(longitude) && Number.isFinite(latitude)
        ));
        const revision = visibleMarkers.current.revision + 1;
        visibleMarkers.current = { revision, items };
        // 只传绘制需要的字段，人员、工单详情留在后台页面。
        const points = items.map(({ longitude, latitude, color, zIndex, stale, title }) => (
            { longitude, latitude, color, zIndex, stale, title }
        ));
        port.postMessage({ type: 'markers', revision, points, fitToMarkers });
    }, [port, picking, markers, fitToMarkers]);

    const selectedLongitude = selectedPoint?.gcjLongitude;
    const selectedLatitude = selectedPoint?.gcjLatitude;
    useEffect(() => {
        if (!port || !picking || !Number.isFinite(selectedLongitude) || !Number.isFinite(selectedLatitude)) return;
        port.postMessage({ type: 'set-point', longitude: selectedLongitude, latitude: selectedLatitude });
    }, [port, picking, selectedLongitude, selectedLatitude]);

    const connectFrame = ({ currentTarget }) => {
        if (port) return;
        setReady(false);
        setError('');
        const { port1, port2 } = new MessageChannel();
        setPort(port1);
        // sandbox 使子文档的 origin 不透明，初始化数据只通过转交的端口传递。
        currentTarget.contentWindow.postMessage({ type: 'ereport-amap-connect' }, '*', [port2]);
        port1.postMessage({ type: 'initialize', jsApiKey, securityJsCode, picking });
    };

    return (
        <>
            <Box
                component="iframe"
                src="/amap-frame.html"
                sandbox="allow-scripts"
                title={picking ? '地图选点底图' : '登录态态势地图底图'}
                onLoad={connectFrame}
                sx={{ display: 'block', width: '100%', height: '100%', border: 0 }}
            />
            {!ready && !error && (
                <MapLoading />
            )}
            {error && <MapError message={error} onRetry={onRetry} />}
        </>
    );
}

function MapLoading() {
    return (
        <Stack
            spacing={1}
            alignItems="center"
            justifyContent="center"
            role="status"
            sx={{ position: 'absolute', inset: 0, bgcolor: 'background.paper' }}
        >
            <CircularProgress size={28} />
            <Typography variant="body2" color="text.secondary">正在加载地图</Typography>
        </Stack>
    );
}

function MapError({ message, onRetry }) {
    const retry = onRetry && <Button type="button" size="small" color="inherit" onClick={onRetry}>重试地图</Button>;
    return (
        <Box sx={{ position: 'absolute', inset: 0, display: 'flex', alignItems: 'center', p: 2, bgcolor: 'background.paper' }}>
            <Alert severity="warning" action={retry} sx={{ width: '100%' }}>{message}</Alert>
        </Box>
    );
}

const NO_MARKERS = [];

export default function AmapMapCanvas({
    mapConfig,
    loading = false,
    markers = NO_MARKERS,
    fitToMarkers,
    onMarkerClick,
    onPointSelect,
    selectedPoint,
    height = 520,
}) {
    const [attempt, setAttempt] = useState(0);
    const jsApiKey = mapConfig?.jsApiKey?.trim();
    const securityJsCode = mapConfig?.securityJsCode?.trim() || '';
    return (
        <Box sx={{ position: 'relative', height, width: '100%', borderRadius: 1, overflow: 'hidden' }}>
            {loading && <MapLoading />}
            {!loading && jsApiKey && (
                <AmapMapFrame
                    key={`${jsApiKey}:${securityJsCode}:${attempt}`}
                    jsApiKey={jsApiKey}
                    securityJsCode={securityJsCode}
                    markers={markers}
                    fitToMarkers={fitToMarkers}
                    onMarkerClick={onMarkerClick}
                    onPointSelect={onPointSelect}
                    selectedPoint={selectedPoint}
                    onRetry={() => setAttempt(current => current + 1)}
                />
            )}
            {!loading && !jsApiKey && (
                <MapError message="地图服务未配置。请联系管理员在系统配置中填写高德 Web 端 JS API 密钥。" />
            )}
        </Box>
    );
}
