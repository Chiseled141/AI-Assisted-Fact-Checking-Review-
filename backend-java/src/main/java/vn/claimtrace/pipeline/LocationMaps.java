package vn.claimtrace.pipeline;

import java.io.IOException;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Component
class LocationMaps {
    private static final String VIETNAM = "vn";
    private static final Map<String, String> ISLANDS = Map.of("hoang-sa", "Hoàng Sa", "truong-sa", "Trường Sa");
    private final JsonMapper json;
    private final JsonNode names;
    private final Map<String, String> states;
    private final Map<String, String> provinces;
    private final Map<String, String> islands = new HashMap<>();

    LocationMaps(JsonMapper json) throws IOException {
        this.json = json;
        try (var resource = new ClassPathResource("map_places.json").getInputStream()) {
            names = json.readTree(resource);
        }
        states = index(names.path("us_states"));
        provinces = index(names.path("provinces"));
        Map.ofEntries(Map.entry("Hanoi", "vn-318"), Map.entry("Sài Gòn", "vn-hc"), Map.entry("TP.HCM", "vn-hc"),
            Map.entry("TPHCM", "vn-hc"), Map.entry("Ho Chi Minh City", "vn-hc"), Map.entry("Huế", "vn-tt"),
            Map.entry("Vũng Tàu", "vn-bv"), Map.entry("Dak Lak", "vn-723"), Map.entry("Dak Nong", "vn-6365"))
            .forEach((name, code) -> provinces.put(fold(name), code));
        Set.of("Hoàng Sa", "quần đảo Hoàng Sa", "huyện đảo Hoàng Sa", "Paracel", "Paracel Islands", "Hoang Sa Islands")
            .forEach(name -> islands.put(fold(name), "hoang-sa"));
        Set.of("Trường Sa", "quần đảo Trường Sa", "huyện đảo Trường Sa", "Spratly", "Spratly Islands", "Truong Sa Islands")
            .forEach(name -> islands.put(fold(name), "truong-sa"));
    }

    ObjectNode build(JsonNode claim) {
        var foundStates = new LinkedHashMap<String, String>();
        var foundProvinces = new LinkedHashMap<String, String>();
        var countries = new LinkedHashMap<String, String>();
        var regions = new HashMap<String, ArrayNode>();
        String text = claim.path("text").asString("").toLowerCase(Locale.ROOT);
        boolean elsewhere = false;
        for (var place : claim.path("map_places").valueStream().limit(8).toList()) {
            String country = place.path("country").asString("").toLowerCase(Locale.ROOT);
            String name = place.path("name").asString("").strip();
            String region = place.path("region").asString("").strip();
            String stateName = region.isEmpty() ? name : region;
            String state = country.equals("us") ? states.get(fold(stateName)) : null;
            if (state != null && text.contains(stateName.toLowerCase(Locale.ROOT))) {
                foundStates.putIfAbsent(state, stateName);
                continue;
            }
            if (name.isEmpty() || !text.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            elsewhere = true;
            String folded = fold(name);
            if (islands.containsKey(folded)) {
                foundProvinces.putIfAbsent(islands.get(folded), name);
            } else if (names.path("countries").has(country)) {
                if (!country.equals(VIETNAM)) {
                    countries.putIfAbsent(country, name);
                    if (!region.isEmpty() && text.contains(region.toLowerCase(Locale.ROOT))) {
                        regions.computeIfAbsent(country, ignored -> json.createArrayNode()).addObject().put("name", region);
                    }
                } else if (provinces.containsKey(folded)) {
                    foundProvinces.putIfAbsent(provinces.get(folded), name);
                } else if (folded.equals("vietnam")) {
                    countries.putIfAbsent(country, name);
                }
            }
        }

        String zoom = claim.path("map_zoom").asString("");
        if (!foundStates.isEmpty() && !elsewhere) {
            return map("us", zoom, foundStates, names.path("us_states"), Map.of());
        }
        if (!foundStates.isEmpty()) {
            countries.putIfAbsent("us", foundStates.firstEntry().getValue());
            regions.put("us", regionList(foundStates));
        }
        if (foundProvinces.isEmpty() && (countries.isEmpty() || countries.keySet().equals(Set.of(VIETNAM)))) {
            return null;
        }
        if (countries.isEmpty()) {
            return map("vietnam", zoom, foundProvinces, names.path("provinces"), Map.of());
        }
        if (!foundProvinces.isEmpty()) {
            countries.putIfAbsent(VIETNAM, foundProvinces.firstEntry().getValue());
            regions.put(VIETNAM, regionList(foundProvinces));
        }
        return map("world", zoom, countries, names.path("countries"), regions);
    }

    private ArrayNode regionList(Map<String, String> places) {
        var result = json.createArrayNode();
        places.forEach((code, name) -> result.addObject().put("code", code).put("name", name));
        return result;
    }

    private ObjectNode map(String kind, String zoom, Map<String, String> found, JsonNode labels, Map<String, ArrayNode> regions) {
        var result = json.createObjectNode().put("map", kind);
        if (Set.of("close", "region", "wide").contains(zoom)) {
            result.put("zoom", zoom);
        }
        var places = result.putArray("places");
        found.forEach((code, named) -> {
            var place = places.addObject().put("code", code).put("name", ISLANDS.getOrDefault(code, labels.path(code).asString(named)))
                .put("named", named);
            if (regions.containsKey(code)) {
                place.set("regions", regions.get(code));
            }
        });
        return result;
    }

    private static Map<String, String> index(JsonNode values) {
        var result = new HashMap<String, String>();
        values.properties().forEach(entry -> result.put(fold(entry.getValue().asString()), entry.getKey()));
        return result;
    }

    private static String fold(String name) {
        var normalized = Normalizer.normalize(name.toLowerCase(Locale.ROOT).replace('đ', 'd').replace('.', ' '), Normalizer.Form.NFD)
            .replaceAll("\\p{M}+", "").strip().replaceAll("(?U)\\s+", " ");
        return normalized.replaceAll("^(tinh|thanh pho|tp|province of|city of)\\s+|\\s+(province|city)$", "")
            .replace(" ", "").replace("-", "");
    }
}
