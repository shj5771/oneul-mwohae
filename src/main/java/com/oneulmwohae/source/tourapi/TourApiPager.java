package com.oneulmwohae.source.tourapi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/** totalCount 만큼 페이지를 넘겨 전부 가져온다. */
final class TourApiPager {

    /** 페이지 수 상한. totalCount 가 잘못 오더라도 무한 루프·호출 한도 소진을 막는다. */
    static final int MAX_PAGES = 20;

    private TourApiPager() {
    }

    static List<JsonNode> fetchAll(TourApiClient client, TourApiProperties properties,
                                   String operation, Map<String, String> baseParams) {
        List<JsonNode> all = new ArrayList<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            Map<String, String> params = new LinkedHashMap<>(baseParams);
            params.put("numOfRows", Integer.toString(properties.pageSize()));
            params.put("pageNo", Integer.toString(page));
            TourApiPage result = TourApiPage.parse(operation, client.get(operation, params));
            all.addAll(result.items());
            if (result.items().isEmpty() || all.size() >= result.totalCount()) {
                return all;
            }
        }
        throw new TourApiException(operation + " 페이지 수가 상한(" + MAX_PAGES + ")을 넘음");
    }
}
