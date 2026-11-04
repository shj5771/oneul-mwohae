package com.oneulmwohae.source.tourapi;

import java.util.ArrayList;
import java.util.List;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** TourAPI 목록 응답 한 페이지. */
record TourApiPage(List<JsonNode> items, int totalCount) {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    /**
     * TourAPI 응답 특이사항:
     * <ul>
     *   <li>키 오류 등은 _type=json 을 줘도 XML 로 온다</li>
     *   <li>결과가 0건이면 items 가 객체가 아니라 빈 문자열("")이다</li>
     *   <li>결과가 1건이면 item 이 배열이 아니라 객체로 올 수 있다</li>
     * </ul>
     */
    static TourApiPage parse(String operation, String body) {
        if (body == null || body.isBlank()) {
            throw new TourApiException(operation + " 응답이 비어 있음");
        }
        String trimmed = body.stripLeading();
        if (!trimmed.startsWith("{")) {
            throw new TourApiException(operation + " JSON 이 아닌 응답: " + snippet(trimmed));
        }
        JsonNode root = MAPPER.readTree(body);
        JsonNode response = root.path("response");
        String code = response.path("header").path("resultCode").asString("");
        if (!"0000".equals(code)) {
            String msg = response.path("header").path("resultMsg").asString("");
            if (response.isMissingNode()) {
                // 일부 오류는 {"resultCode": ..., "resultMsg": ...} 형태로 바로 온다
                code = root.path("resultCode").asString("");
                msg = root.path("resultMsg").asString("");
            }
            throw new TourApiException(operation + " 오류 코드 " + code + " " + msg);
        }
        JsonNode body0 = response.path("body");
        int total = body0.path("totalCount").asInt(0);
        JsonNode item = body0.path("items").path("item");
        List<JsonNode> items = new ArrayList<>();
        if (item.isArray()) {
            item.forEach(items::add);
        } else if (item.isObject()) {
            items.add(item);
        }
        return new TourApiPage(items, total);
    }

    private static String snippet(String s) {
        String oneLine = s.replaceAll("\\s+", " ");
        return oneLine.length() <= 200 ? oneLine : oneLine.substring(0, 200);
    }
}
