import apiClient from './apiClient';

export const fetchReverseGeocode = (gpsCoordinates, signal) => {
    return apiClient.get('/location/reverse-geocode', {
        params: { gpsCoordinates },
        signal,
    });
};

export const fetchGeocode = (keyword, options = {}) => apiClient.get('/location/geocode', {
    ...options,
    params: { keyword },
});
