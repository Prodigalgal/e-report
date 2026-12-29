import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
    Alert,
    Box,
    Button,
    Chip,
    CircularProgress,
    Divider,
    List,
    ListItemButton,
    ListItemText,
    MenuItem,
    Stack,
    TextField,
    Typography,
} from '@mui/material';
import MyLocationIcon from '@mui/icons-material/MyLocation';
import PlaceIcon from '@mui/icons-material/Place';
import ContentPasteGoIcon from '@mui/icons-material/ContentPasteGo';

import AmapMapCanvas from '../map/AmapMapCanvas';
import { fetchGeocode } from '../../services/locationApiService';
import { recognizeCoordinate } from '../../services/sessionLocationApiService';
import {
    COORDINATE_STANDARD_OPTIONS,
    COORDINATE_STANDARDS,
    distanceMeters,
    formatContractCoordinates,
    formatDistance,
} from '../../utils/coordinateStandards';

function CoordinatePicker({ mapPickerEnabled = false, mapConfig, onChange, onResolvingChange, height = 360 }) {
    const [errorMessage, setErrorMessage] = useState('');
    const [pasteText, setPasteText] = useState('');
    const [declaredStandard, setDeclaredStandard] = useState('');
    const [searchKeyword, setSearchKeyword] = useState('');
    const [searchResults, setSearchResults] = useState([]);
    const [searching, setSearching] = useState(false);
    const [recognizing, setRecognizing] = useState(false);
    const [recognition, setRecognition] = useState(null);
    const [selection, setSelection] = useState(null);
    const [addressDraft, setAddressDraft] = useState('');
    const [resolving, setResolving] = useState(false);
    const selectionRequest = useRef(null);
    const searchRequest = useRef(null);
    const addressOverride = useRef(null);

    useEffect(() => () => {
        selectionRequest.current?.abort();
        searchRequest.current?.abort();
    }, []);

    // 地图只传回 GCJ-02。服务端统一换算 WGS84，并返回可用地址。
    const adopt = useCallback(async (point) => {
        const { gcj02Longitude: gcjLongitude, gcj02Latitude: gcjLatitude } = point;
        if (!Number.isFinite(gcjLongitude) || !Number.isFinite(gcjLatitude)) {
            setErrorMessage('这个地点没有有效坐标，请重新选点。');
            return;
        }

        selectionRequest.current?.abort();
        const request = new AbortController();
        selectionRequest.current = request;
        addressOverride.current = null;
        setAddressDraft(point.address || '');
        setErrorMessage('');
        setSelection({ gcjLongitude, gcjLatitude });

        const needsConversion = !point.gpsCoordinates;
        setResolving(needsConversion);
        onResolvingChange?.(needsConversion);
        try {
            const converted = needsConversion
                ? (await recognizeCoordinate(
                    formatContractCoordinates(gcjLatitude, gcjLongitude),
                    COORDINATE_STANDARDS.GCJ02,
                    { signal: request.signal },
                )).data
                : point;

            if (request.signal.aborted) return;
            const { gpsCoordinates, wgs84Longitude, wgs84Latitude } = converted || {};
            if (!gpsCoordinates || !Number.isFinite(wgs84Longitude) || !Number.isFinite(wgs84Latitude)) {
                setErrorMessage('坐标转换失败，请重试或手动填入经纬度。');
                return;
            }
            const addressEdited = addressOverride.current !== null;
            const address = addressOverride.current ?? (point.address || converted.address || '');
            setSelection({ gcjLongitude, gcjLatitude, wgs84Longitude, wgs84Latitude });
            setAddressDraft(address);
            onChange?.({ gpsCoordinates, location: address, addressEdited, mapPicked: point.mapPicked === true });
        } catch (error) {
            if (!request.signal.aborted) {
                setErrorMessage(error?.response?.data?.message || '坐标转换失败，请重试或手动填入经纬度。');
            }
        } finally {
            if (!request.signal.aborted) {
                setResolving(false);
                onResolvingChange?.(false);
            }
        }
    }, [onChange, onResolvingChange]);

    const handlePointSelect = useCallback((longitude, latitude) => {
        setRecognition(null);
        void adopt({ mapPicked: true, gcj02Longitude: longitude, gcj02Latitude: latitude });
    }, [adopt]);

    const runSearch = async () => {
        const keyword = searchKeyword.trim();
        if (!keyword || searching) return;
        const request = new AbortController();
        searchRequest.current = request;
        setSearching(true);
        setSearchResults([]);
        setErrorMessage('');
        try {
            const { data } = await fetchGeocode(keyword, { signal: request.signal });
            if (request.signal.aborted) return;
            const candidates = data?.candidates?.filter(point => (
                Number.isFinite(point.gcj02Longitude) && Number.isFinite(point.gcj02Latitude)
            )) || [];
            if (!candidates.length) {
                setErrorMessage(data?.message || '没有搜索到匹配地点，请换一个关键词或补充城市名。');
                return;
            }
            if (selection) {
                const distanceToSelection = point => distanceMeters(
                    selection.gcjLatitude, selection.gcjLongitude, point.gcj02Latitude, point.gcj02Longitude,
                );
                candidates.sort((first, second) => distanceToSelection(first) - distanceToSelection(second));
            }
            setSearchResults(candidates);
        } catch (error) {
            if (!request.signal.aborted) {
                setErrorMessage(error?.response?.data?.message || '地址搜索失败，请稍后重试。');
            }
        } finally {
            if (!request.signal.aborted) setSearching(false);
        }
    };

    const recognizePasted = async () => {
        const text = pasteText.trim();
        if (!text || recognizing) return;
        selectionRequest.current?.abort();
        const request = new AbortController();
        selectionRequest.current = request;
        setRecognizing(true);
        setResolving(false);
        onResolvingChange?.(true);
        setErrorMessage('');
        try {
            const { data } = await recognizeCoordinate(text, declaredStandard || undefined, { signal: request.signal });
            if (request.signal.aborted) return;
            setRecognition(data);
            if (!data?.recognized) {
                setErrorMessage(data?.message || '未能识别坐标，请检查格式。');
                return;
            }
            await adopt(pickPreferredCandidate(data));
        } catch (error) {
            if (!request.signal.aborted) {
                setErrorMessage(error?.response?.data?.message || '坐标识别失败，请稍后重试。');
            }
        } finally {
            setRecognizing(false);
            if (!request.signal.aborted) onResolvingChange?.(false);
        }
    };

    const handleAddressDraftChange = (value) => {
        addressOverride.current = value;
        setAddressDraft(value);
        if (selection && !resolvedContract) return;
        onChange?.({ location: value, addressEdited: true });
    };

    const candidates = recognition?.candidates || [];
    const resolvedContract = Number.isFinite(selection?.wgs84Longitude) && Number.isFinite(selection?.wgs84Latitude)
        ? formatContractCoordinates(selection.wgs84Latitude, selection.wgs84Longitude)
        : '';
    // 用户在多候选间切换后，展示当前选择与识别首选的偏移，帮助判断是否选错坐标系。
    const preferredCandidate = candidates.find(candidate => candidate.preferred) || null;
    const preferredOffset = (() => {
        if (!resolvedContract || !preferredCandidate) return null;
        return distanceMeters(
            selection.wgs84Latitude, selection.wgs84Longitude,
            preferredCandidate.wgs84Latitude, preferredCandidate.wgs84Longitude,
        );
    })();

    return (
        <Stack spacing={2}>
            {mapPickerEnabled && (
                <Box sx={{ border: 1, borderColor: 'divider', borderRadius: 1 }}>
                    <AmapMapCanvas
                        mapConfig={mapConfig}
                        loading={mapConfig === undefined}
                        height={height}
                        selectedPoint={selection}
                        onPointSelect={handlePointSelect}
                    />
                </Box>
            )}
            <Typography variant="caption" color="text.secondary">
                {mapPickerEnabled && '点击地图取点或拖动标记微调。'}搜索地址或粘贴坐标后，请核对工单地点。
            </Typography>

            <Stack direction="row" spacing={1} alignItems="flex-start">
                <TextField
                    label="按地址搜索"
                    value={searchKeyword}
                    onChange={(event) => setSearchKeyword(event.target.value)}
                    onKeyDown={(event) => {
                        if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
                            event.preventDefault();
                            void runSearch();
                        }
                    }}
                    size="small"
                    fullWidth
                    placeholder="例如：漳州市医院"
                />
                <Button
                    onClick={runSearch}
                    disabled={searching || !searchKeyword.trim()}
                    variant="outlined"
                    sx={{ minWidth: 96, height: 40, flexShrink: 0 }}
                >
                    {searching ? '搜索中' : '搜索'}
                </Button>
            </Stack>
            {searchResults.length > 0 && (
                <List dense sx={{ maxHeight: 200, overflowY: 'auto', border: 1, borderColor: 'divider', borderRadius: 1 }}>
                    {searchResults.map((result, index) => (
                        <ListItemButton
                            key={result.gpsCoordinates + ":" + index}
                            onClick={() => {
                                setRecognition(null);
                                void adopt(result);
                            }}
                        >
                            <ListItemText
                                primary={result.name}
                                secondary={result.address}
                                primaryTypographyProps={{ variant: 'body2' }}
                                secondaryTypographyProps={{ variant: 'caption' }}
                            />
                        </ListItemButton>
                    ))}
                </List>
            )}

            <Divider />

            <Stack direction={{ xs: 'column', sm: 'row' }} spacing={1} alignItems={{ xs: 'stretch', sm: 'flex-start' }}>
                <TextField
                    label="粘贴坐标"
                    value={pasteText}
                    onChange={(event) => setPasteText(event.target.value)}
                    size="small"
                    fullWidth
                    multiline
                    minRows={1}
                    maxRows={3}
                    placeholder="例如：117.647,24.513 或 lat: 24.513 lng: 117.647"
                />
                <TextField
                    select
                    label="坐标系"
                    value={declaredStandard}
                    onChange={(event) => setDeclaredStandard(event.target.value)}
                    size="small"
                    sx={{ minWidth: { sm: 170 }, flexShrink: 0 }}
                >
                    <MenuItem value="">自动识别</MenuItem>
                    {COORDINATE_STANDARD_OPTIONS.map(option => (
                        <MenuItem key={option.value} value={option.value}>{option.label}</MenuItem>
                    ))}
                </TextField>
                <Button
                    onClick={recognizePasted}
                    disabled={recognizing || !pasteText.trim()}
                    variant="outlined"
                    startIcon={<ContentPasteGoIcon />}
                    sx={{ minWidth: 110, height: 40, flexShrink: 0 }}
                >
                    {recognizing ? '识别中' : '识别'}
                </Button>
            </Stack>

            {(recognition?.message || recognition?.notes?.length > 0) && (
                <Alert severity={recognition?.confident ? 'info' : 'warning'}>
                    {recognition.message}
                    {recognition.notes?.map(note => (
                        <Typography key={note} variant="caption" display="block">{note}</Typography>
                    ))}
                </Alert>
            )}

            {candidates.length > 1 && (
                <Stack spacing={1}>
                    <Typography variant="caption" color="text.secondary">
                        不同坐标系相差可达数百米，请选择与目标地址相符的一项：
                    </Typography>
                    {candidates.map(candidate => (
                        <Stack
                            key={candidate.standard}
                            direction="row"
                            spacing={1}
                            alignItems="center"
                            sx={{ p: 1, border: 1, borderColor: 'divider', borderRadius: 1 }}
                        >
                            <Chip
                                size="small"
                                label={candidate.standardDisplayName}
                                color={candidate.preferred ? 'primary' : 'default'}
                                variant={candidate.preferred ? 'filled' : 'outlined'}
                            />
                            <Typography variant="caption" sx={{ flex: 1 }}>
                                {candidate.address || '该坐标未解析出地址'}
                                {Number.isFinite(candidate.offsetFromPreferredMeters) && candidate.offsetFromPreferredMeters > 1
                                    ? `（与首选相差 ${formatDistance(candidate.offsetFromPreferredMeters)}）`
                                    : ''}
                            </Typography>
                            <Button size="small" onClick={() => adopt(candidate)}>采用</Button>
                        </Stack>
                    ))}
                </Stack>
            )}

            <Divider />

            <Stack spacing={1}>
                <Stack direction="row" spacing={1} alignItems="center">
                    <PlaceIcon fontSize="small" color={resolvedContract ? 'primary' : 'disabled'} />
                    <Typography variant="body2">
                        {resolvedContract
                            ? `已选坐标：${resolvedContract}（WGS84，系统存储标准）`
                            : '尚未选择坐标'}
                    </Typography>
                </Stack>
                {mapPickerEnabled && Number.isFinite(selection?.gcjLongitude) && (
                    <Typography variant="caption" color="text.secondary">
                        地图展示坐标（GCJ-02）：{formatContractCoordinates(selection.gcjLatitude, selection.gcjLongitude)}
                    </Typography>
                )}
                {Number.isFinite(preferredOffset) && preferredOffset > 1 && (
                    <Typography variant="caption" color="text.secondary">
                        当前选择与识别首选相差 {formatDistance(preferredOffset)}
                    </Typography>
                )}
                {resolving && (
                    <Stack direction="row" spacing={1} alignItems="center" role="status">
                        <CircularProgress size={14} />
                        <Typography variant="caption" color="text.secondary">正在解析坐标与地址</Typography>
                    </Stack>
                )}
                {addressDraft && (
                    <Stack direction="row" spacing={1} alignItems="center">
                        <MyLocationIcon fontSize="small" color="action" />
                        <Typography variant="body2" color="text.secondary">{addressDraft}</Typography>
                    </Stack>
                )}
                <TextField
                    label="工单地点（可修改）"
                    value={addressDraft}
                    onChange={(event) => handleAddressDraftChange(event.target.value)}
                    helperText={resolvedContract && !addressDraft.trim() ? '当前坐标未解析到地址，请手动填写地点。' : undefined}
                    size="small"
                    fullWidth
                    multiline
                    minRows={1}
                    maxRows={3}
                    placeholder="坐标已选，如有需要可补充或修正详细地点"
                />
            </Stack>

            {errorMessage && (
                <Alert severity="warning" onClose={() => setErrorMessage('')}>{errorMessage}</Alert>
            )}
        </Stack>
    );
}

const pickPreferredCandidate = (data) => {
    if (data.confident) {
        return data;
    }
    return data.candidates?.find(candidate => candidate.preferred) || data;
};

export default CoordinatePicker;
