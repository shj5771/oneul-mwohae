package com.oneulmwohae.matching;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;

/** src/test/resources/matching 의 장소 목록·라벨을 DB에 넣는 도우미. */
final class MatchingFixtures {

    record Label(String productId, String category, String title, String expectedPlaceId) {
    }

    private MatchingFixtures() {
    }

    static void loadPlaces(JdbcTemplate jdbc, Instant now) {
        for (String[] r : csv("places.csv")) {
            jdbc.update("""
                    INSERT INTO place (content_id, content_type, title, location, synced_at)
                    VALUES (?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326), ?)
                    """, r[0], Integer.parseInt(r[1]), r[2], Double.parseDouble(r[3]), Double.parseDouble(r[4]),
                    Timestamp.from(now));
        }
    }

    static List<Label> labels() {
        return csv("labels.csv").stream().map(r -> new Label(r[0], r[1], r[2], r[3].isEmpty() ? null : r[3])).toList();
    }

    static long insertListing(JdbcTemplate jdbc, String productId, String category, String title, Instant now) {
        Timestamp ts = Timestamp.from(now);
        return jdbc.queryForObject("""
                INSERT INTO listing (source, external_id, title, url, category, price, status, content_hash,
                                     first_seen_at, last_seen_at, updated_at)
                VALUES ('MYREALTRIP', ?, ?, 'https://example.com', ?, 10000, 'ACTIVE', 'x', ?, ?, ?)
                RETURNING id
                """, Long.class, productId, title, category, ts, ts, ts);
    }

    /** 따옴표로 감싼 필드(쉼표 포함)를 처리하는 최소 CSV 리더. 헤더는 건너뛴다. */
    private static List<String[]> csv(String name) {
        try (var in = MatchingFixtures.class.getResourceAsStream("/matching/" + name);
             var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            List<String[]> rows = new ArrayList<>();
            reader.readLine();
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) rows.add(parse(line));
            }
            return rows;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String[] parse(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                else if (ch == '"') quoted = false;
                else cur.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == ',') { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(ch);
        }
        out.add(cur.toString());
        return out.toArray(String[]::new);
    }
}
