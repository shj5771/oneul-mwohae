package com.oneulmwohae.source.tourapi;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.Map;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

class HttpTourApiClient implements TourApiClient {

    private final RestClient restClient;
    private final TourApiProperties properties;

    HttpTourApiClient(TourApiProperties properties) {
        this.properties = properties;
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(properties.timeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(properties.timeout());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public String get(String operation, Map<String, String> params) {
        UriComponentsBuilder uri = UriComponentsBuilder.fromUriString(properties.baseUrl())
                .pathSegment(operation)
                .queryParam("serviceKey", properties.serviceKey())
                .queryParam("MobileOS", "ETC")
                .queryParam("MobileApp", "oneulmwohae")
                .queryParam("_type", "json");
        params.forEach(uri::queryParam);
        URI target = uri.encode().build().toUri();
        try {
            return restClient.get().uri(target).retrieve().body(String.class);
        } catch (RestClientResponseException e) {
            throw new TourApiException(operation + " HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            // 기본 예외 메시지에는 serviceKey 가 포함된 URL 이 들어가므로 그대로 올리지 않는다.
            Throwable cause = e.getMostSpecificCause();
            throw new TourApiException(operation + " 호출 실패: " + cause.getClass().getSimpleName());
        }
    }
}
