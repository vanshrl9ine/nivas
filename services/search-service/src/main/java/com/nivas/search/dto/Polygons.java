package com.nivas.search.dto;

import java.util.ArrayList;
import java.util.List;

import com.nivas.web.SearchApiException;

/**
 * Parses the {@code polygon} search parameter (BE2-27, §3.4): {@code
 * lat,lon;lat,lon;…}. Three to {@link #MAX_VERTICES} distinct vertices; the
 * ring may be sent closed or open. Anything else is 400 {@code
 * invalid_parameter}, never a 500 from Elasticsearch.
 */
public final class Polygons {

    public static final int MAX_VERTICES = 20;

    private Polygons() {
    }

    /** The vertices as {lat, lon}, without a closing repeat of the first. */
    public static List<double[]> parse(String polygon) {
        String[] points = polygon.trim().split(";");
        List<double[]> vertices = new ArrayList<>(points.length);
        for (String point : points) {
            if (point.isBlank()) {
                continue;
            }
            String[] parts = point.split(",");
            if (parts.length != 2) {
                throw SearchApiException.invalidParameter("polygon must be lat,lon pairs separated by ';'");
            }
            double lat;
            double lon;
            try {
                lat = Double.parseDouble(parts[0].trim());
                lon = Double.parseDouble(parts[1].trim());
            } catch (NumberFormatException e) {
                throw SearchApiException.invalidParameter("polygon must be lat,lon pairs separated by ';'");
            }
            if (!(lat >= -90 && lat <= 90) || !(lon >= -180 && lon <= 180)) {
                throw SearchApiException.invalidParameter("polygon latitudes must be within ±90 and longitudes "
                        + "within ±180");
            }
            vertices.add(new double[] { lat, lon });
        }
        if (vertices.size() > 1) {
            double[] first = vertices.getFirst();
            double[] last = vertices.getLast();
            if (first[0] == last[0] && first[1] == last[1]) {
                vertices.removeLast();
            }
        }
        if (vertices.size() > MAX_VERTICES) {
            throw SearchApiException.invalidParameter("polygon has more than " + MAX_VERTICES + " vertices");
        }
        if (vertices.stream().map(v -> v[0] + "," + v[1]).distinct().count() < 3) {
            throw SearchApiException.invalidParameter("polygon needs at least 3 distinct vertices");
        }
        return vertices;
    }
}
