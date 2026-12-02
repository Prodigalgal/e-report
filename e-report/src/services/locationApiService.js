import apiClient from './apiClient';

export const fetchReverseGeocode = (gpsCoordinates) => {
    return apiClient.get('/location/reverse-geocode', {
        params: { gpsCoordinates },
    });
};

export const fetchGeocode = (keyword, options = {}) => apiClient.get('/location/geocode', {
    ...options,
    params: { keyword },
});
