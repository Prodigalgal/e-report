import React, { useEffect, useRef, useState } from 'react';
import { Alert, Box, CircularProgress, Stack, Typography } from '@mui/material';

function AmapMapFrame({ jsApiKey, securityJsCode, markers, fitToMarkers, onMarkerClick }) {
    const [port, setPort] = useState(null);
    const [ready, setReady] = useState(false);
    const [error, setError] = useState('');
    const visibleMarkers = useRef({ revision: 0, items: [] });

    useEffect(() => {
        if (ready || error) return undefined;
        const timeout = window.setTimeout(() => setError('地图加载超时，请刷新后重试。'), 25000);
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
                setError('地图加载失败，请检查网络或高德域名白名单配置。');
            } else if (data?.type === 'marker-click' && data.revision === visibleMarkers.current.revision) {
                const item = visibleMarkers.current.items[data.index];
                if (item) onMarkerClick?.(item);
            }
        };
        return () => { port.onmessage = null; };
    }, [port, onMarkerClick]);

    useEffect(() => {
        if (!port) return;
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
    }, [port, markers, fitToMarkers]);

    const connectFrame = ({ currentTarget }) => {
        setReady(false);
        setError('');
        const { port1, port2 } = new MessageChannel();
        setPort(port1);
        // sandbox 使子文档的 origin 不透明，初始化数据只通过转交的端口传递。
        currentTarget.contentWindow.postMessage({ type: 'ereport-amap-connect' }, '*', [port2]);
        port1.postMessage({ type: 'initialize', jsApiKey, securityJsCode });
    };

    return (
        <>
            <Box
                component="iframe"
                src="/amap-frame.html"
                sandbox="allow-scripts"
                title="登录态态势地图底图"
                onLoad={connectFrame}
                sx={{ display: 'block', width: '100%', height: '100%', border: 0 }}
            />
            {!ready && !error && (
                <Stack
                    spacing={1}
                    alignItems="center"
                    justifyContent="center"
                    sx={{ position: 'absolute', inset: 0, bgcolor: 'background.paper' }}
                >
                    <CircularProgress size={28} />
                    <Typography variant="body2" color="text.secondary">正在加载地图</Typography>
                </Stack>
            )}
            {error && <MapError message={error} />}
        </>
    );
}

function MapError({ message }) {
    return (
        <Box sx={{ position: 'absolute', inset: 0, display: 'flex', alignItems: 'center', p: 2, bgcolor: 'background.paper' }}>
            <Alert severity="warning" sx={{ width: '100%' }}>{message}</Alert>
        </Box>
    );
}

export default function AmapMapCanvas({ mapConfig, markers, fitToMarkers, onMarkerClick, height = 520 }) {
    const jsApiKey = mapConfig?.jsApiKey?.trim();
    const securityJsCode = mapConfig?.securityJsCode?.trim() || '';
    return (
        <Box sx={{ position: 'relative', height, width: '100%', borderRadius: 1, overflow: 'hidden' }}>
            {jsApiKey ? (
                <AmapMapFrame
                    key={`${jsApiKey}:${securityJsCode}`}
                    jsApiKey={jsApiKey}
                    securityJsCode={securityJsCode}
                    markers={markers}
                    fitToMarkers={fitToMarkers}
                    onMarkerClick={onMarkerClick}
                />
            ) : (
                <MapError message="地图服务未配置。请联系管理员在系统配置中填写高德 Web 端 JS API 密钥。" />
            )}
        </Box>
    );
}
