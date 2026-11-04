package com.oneulmwohae.source.myrealtrip;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * searchTnas 결과 한 페이지.
 * 결과가 있으면 화면용 위젯 JSON(ListView)으로, 없으면 {"products": [], "pagination": ...} 으로 온다.
 * 위젯 구조가 바뀌면 항목이 비정상으로 파싱되고, 수집 단계의 '건수 급감 감지'에서 걸린다.
 */
record TnaSearchPage(List<TnaItem> items) {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final Pattern PRODUCT_ID = Pattern.compile("/products/(\\d+)");
    private static final Pattern PRICE = Pattern.compile("^([\\d,]+)원");
    private static final Pattern RATING = Pattern.compile("^⭐\\s*([\\d.]+)\\s*\\((\\d+)\\)");

    record TnaItem(String productId, String title, String url, String imageUrl, Integer price) {
    }

    static TnaSearchPage parse(String text) {
        JsonNode root = MAPPER.readTree(text);
        if (root.has("widget")) {
            List<TnaItem> items = new ArrayList<>();
            for (JsonNode child : root.path("widget").path("children")) {
                items.add(parseItem(child));
            }
            return new TnaSearchPage(items);
        }
        JsonNode products = root.path("products");
        if (products.isArray() && products.isEmpty()) {
            return new TnaSearchPage(List.of());
        }
        throw new McpException("알 수 없는 searchTnas 응답 형식: " + root.propertyNames());
    }

    /** 못 읽은 필드는 null 로 둔다. 필수 필드가 없으면 CollectedListing.isValid() 에서 걸러진다. */
    private static TnaItem parseItem(JsonNode item) {
        Fields f = new Fields();
        walk(item, f);
        String productId = null;
        if (f.url != null) {
            Matcher m = PRODUCT_ID.matcher(f.url);
            if (m.find()) {
                productId = m.group(1);
            }
        }
        return new TnaItem(productId, f.title, f.url, f.image, f.price);
    }

    private static final class Fields {
        String title;
        String url;
        String image;
        Integer price;
    }

    private static void walk(JsonNode node, Fields f) {
        if (node.isObject()) {
            switch (node.path("type").asString("")) {
                case "Image" -> {
                    if (f.image == null) f.image = node.path("src").asString(null);
                }
                case "Button" -> {
                    if (f.url == null) f.url = node.path("onClickAction").path("url").asString(null);
                }
                case "Text" -> readText(node.path("value").asString("").strip(), f);
                default -> { }
            }
            node.forEach(child -> walk(child, f));
        } else if (node.isArray()) {
            node.forEach(child -> walk(child, f));
        }
    }

    private static void readText(String value, Fields f) {
        if (value.isEmpty() || RATING.matcher(value).find()) {
            return;
        }
        Matcher price = PRICE.matcher(value);
        if (price.find()) {
            if (f.price == null) {
                f.price = Integer.parseInt(price.group(1).replace(",", ""));
            }
            return;
        }
        if (f.title == null) {
            f.title = value; // 평점·가격이 아닌 첫 텍스트가 상품명
        }
    }
}
