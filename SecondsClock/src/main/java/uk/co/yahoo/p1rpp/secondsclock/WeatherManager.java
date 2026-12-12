/*
 * Copyright © 2026. Released under GPL V3 or later.
 *
 * Retrieves and caches weather from Open-Meteo. No API key or location
 * permission is required: the user supplies a place name in Global Settings.
 */
package uk.co.yahoo.p1rpp.secondsclock;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Shared weather cache and formatter for the clock and home-screen widgets. */
final class WeatherManager {
    static final String LOCATION_KEY = "weatherLocation";
    static final String UNIT_KEY = "weatherUnit";
    static final String ACTION_WEATHER_UPDATED =
            "uk.co.yahoo.p1rpp.secondsclock.WEATHER_UPDATED";
    private static final String PREFS = "SecondsClock";
    private static final long REFRESH_INTERVAL_MS = 30L * 60L * 1000L;
    private static final long RETRY_INTERVAL_MS = 10L * 60L * 1000L;
    private static final ExecutorService EXECUTOR =
            Executors.newSingleThreadExecutor();
    private static final Object LOCK = new Object();
    private static boolean requestRunning;
    private static boolean refreshQueued;

    private WeatherManager() {}

    static String location(Context context) {
        return preferences(context).getString(LOCATION_KEY, "").trim();
    }

    static boolean isFahrenheit(Context context) {
        return !"C".equals(preferences(context).getString(UNIT_KEY, "F"));
    }

    static void setLocation(Context context, String location) {
        Context app = context.getApplicationContext();
        String cleaned = location == null ? "" : location.trim();
        preferences(app).edit()
                .putString(LOCATION_KEY, cleaned)
                .remove("weatherLatitude")
                .remove("weatherLongitude")
                .remove("weatherGeoLocation")
                .remove("weatherTemp")
                .remove("weatherFeels")
                .remove("weatherHumidity")
                .remove("weatherWind")
                .remove("weatherWindDir")
                .remove("weatherHigh")
                .remove("weatherLow")
                .remove("weatherCondition")
                .remove("weatherIcon")
                .putLong("weatherUpdated", 0L)
                .putLong("weatherAttempt", 0L)
                .apply();
        refreshIfNeeded(app, true);
        notifyUpdated(app);
    }

    static void setUnit(Context context, boolean fahrenheit) {
        Context app = context.getApplicationContext();
        preferences(app).edit()
                .putString(UNIT_KEY, fahrenheit ? "F" : "C")
                .remove("weatherTemp")
                .remove("weatherFeels")
                .remove("weatherHumidity")
                .remove("weatherWind")
                .remove("weatherWindDir")
                .remove("weatherHigh")
                .remove("weatherLow")
                .remove("weatherCondition")
                .remove("weatherIcon")
                .putLong("weatherUpdated", 0L)
                .putLong("weatherAttempt", 0L)
                .apply();
        refreshIfNeeded(app, true);
        notifyUpdated(app);
    }

    /** Starts a background refresh when the cached observation is stale. */
    static void refreshIfNeeded(Context context) {
        refreshIfNeeded(context, false);
    }

    private static void refreshIfNeeded(Context context, boolean force) {
        final Context app = context.getApplicationContext();
        final SharedPreferences prefs = preferences(app);
        final String location = prefs.getString(LOCATION_KEY, "").trim();
        if (location.isEmpty()) return;

        long now = System.currentTimeMillis();
        long updated = prefs.getLong("weatherUpdated", 0L);
        long attempted = prefs.getLong("weatherAttempt", 0L);
        if (!force && now - updated < REFRESH_INTERVAL_MS) return;
        if (!force && now - attempted < RETRY_INTERVAL_MS) return;

        synchronized (LOCK) {
            if (requestRunning) {
                if (force) refreshQueued = true;
                return;
            }
            requestRunning = true;
        }
        prefs.edit().putLong("weatherAttempt", now).apply();
        final boolean fahrenheit = isFahrenheit(app);
        EXECUTOR.execute(() -> {
            boolean succeeded = false;
            try {
                double latitude;
                double longitude;
                if (location.equals(prefs.getString("weatherGeoLocation", ""))
                        && prefs.contains("weatherLatitude")
                        && prefs.contains("weatherLongitude")) {
                    latitude = Double.longBitsToDouble(
                            prefs.getLong("weatherLatitude", 0L));
                    longitude = Double.longBitsToDouble(
                            prefs.getLong("weatherLongitude", 0L));
                } else {
                    double[] coordinates = geocode(location);
                    latitude = coordinates[0];
                    longitude = coordinates[1];
                }

                JSONObject response = getJson(
                        "https://api.open-meteo.com/v1/forecast?latitude="
                        + latitude + "&longitude=" + longitude
                        + "&current=temperature_2m,relative_humidity_2m,"
                        + "apparent_temperature,is_day,weather_code,"
                        + "wind_speed_10m,wind_direction_10m"
                        + "&daily=temperature_2m_max,temperature_2m_min"
                        + "&temperature_unit=" + (fahrenheit ? "fahrenheit" : "celsius")
                        + "&wind_speed_unit=" + (fahrenheit ? "mph" : "kmh")
                        + "&timezone=auto&forecast_days=1");
                JSONObject current = response.getJSONObject("current");
                JSONObject daily = response.getJSONObject("daily");
                JSONArray highs = daily.getJSONArray("temperature_2m_max");
                JSONArray lows = daily.getJSONArray("temperature_2m_min");
                int code = current.getInt("weather_code");
                String suffix = fahrenheit ? "°F" : "°C";
                String speedSuffix = fahrenheit ? " mph" : " km/h";

                // Do not let a slow response for an old place overwrite a newer choice.
                if (!location.equals(prefs.getString(LOCATION_KEY, "").trim())
                        || fahrenheit != isFahrenheit(app)) {
                    succeeded = false;
                } else {
                    prefs.edit()
                            .putLong("weatherLatitude", Double.doubleToRawLongBits(latitude))
                            .putLong("weatherLongitude", Double.doubleToRawLongBits(longitude))
                            .putString("weatherGeoLocation", location)
                            .putString("weatherTemp", number(current.getDouble("temperature_2m")) + suffix)
                            .putString("weatherFeels", number(current.getDouble("apparent_temperature")) + suffix)
                            .putString("weatherHumidity", current.getInt("relative_humidity_2m") + "%")
                            .putString("weatherWind", number(current.getDouble("wind_speed_10m")) + speedSuffix)
                            .putString("weatherWindDir", compass(current.getDouble("wind_direction_10m")))
                            .putString("weatherHigh", number(highs.getDouble(0)) + suffix)
                            .putString("weatherLow", number(lows.getDouble(0)) + suffix)
                            .putString("weatherCondition", condition(code))
                            .putString("weatherIcon", icon(code, current.optInt("is_day", 1) == 1))
                            .putLong("weatherUpdated", System.currentTimeMillis())
                            .apply();
                    succeeded = true;
                }
            } catch (Exception ignored) {
                // Keep the last successful observation. A later refresh retries.
            } finally {
                boolean again;
                synchronized (LOCK) {
                    requestRunning = false;
                    again = refreshQueued;
                    refreshQueued = false;
                }
                if (succeeded) notifyUpdated(app);
                if (again) {
                    prefs.edit().putLong("weatherAttempt", 0L).apply();
                    refreshIfNeeded(app, true);
                }
            }
        });
    }

    static boolean hasWeatherTokens(String format) {
        return format != null && format.contains("%{");
    }

    /** Replaces weather tokens with literal text before TextClock/RemoteViews parsing. */
    static String expandTokens(Context context, String format) {
        if (format == null || format.isEmpty() || format.indexOf("%{") < 0) {
            return format;
        }
        SharedPreferences prefs = preferences(context);
        StringBuilder result = new StringBuilder(format.length() + 32);
        for (int index = 0; index < format.length();) {
            if (format.startsWith("%%", index)) {
                result.append("%%");
                index += 2;
                continue;
            }
            if (format.startsWith("%{", index)) {
                int end = format.indexOf('}', index + 2);
                if (end >= 0) {
                    String token = format.substring(index + 2, end);
                    String value = tokenValue(prefs, token);
                    if (value != null) {
                        result.append(value);
                        index = end + 1;
                        continue;
                    }
                }
            }
            result.append(format.charAt(index++));
        }
        return result.toString();
    }

    private static String tokenValue(SharedPreferences prefs, String token) {
        switch (token) {
            case "icon": return prefs.getString("weatherIcon", "🌡️");
            case "condition": return prefs.getString("weatherCondition",
                    prefs.getString(LOCATION_KEY, "").trim().isEmpty()
                            ? "Set weather location" : "Weather unavailable");
            case "temp": return prefs.getString("weatherTemp", "—");
            case "feels": return prefs.getString("weatherFeels", "—");
            case "humidity": return prefs.getString("weatherHumidity", "—");
            case "wind": return prefs.getString("weatherWind", "—");
            case "winddir": return prefs.getString("weatherWindDir", "—");
            case "high": return prefs.getString("weatherHigh", "—");
            case "low": return prefs.getString("weatherLow", "—");
            default: return null;
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static double[] geocode(String place) throws Exception {
        JSONObject response = getJson(
                "https://geocoding-api.open-meteo.com/v1/search?name="
                + URLEncoder.encode(place, "UTF-8")
                + "&count=1&language=en&format=json");
        JSONArray results = response.optJSONArray("results");
        if (results == null || results.length() == 0) {
            throw new IllegalArgumentException("Location not found");
        }
        JSONObject first = results.getJSONObject(0);
        return new double[] { first.getDouble("latitude"), first.getDouble("longitude") };
    }

    private static JSONObject getJson(String address) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(10000);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "SecondsClock/2.7.1");
        try {
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            if (stream == null) throw new IllegalStateException("Weather service unavailable");
            StringBuilder body = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
            }
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Weather service HTTP " + status);
            }
            return new JSONObject(body.toString());
        } finally {
            connection.disconnect();
        }
    }

    private static String number(double value) {
        return String.format(Locale.getDefault(), "%.0f", value);
    }

    private static String compass(double degrees) {
        String[] directions = {"N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
                "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"};
        int index = ((int) Math.floor((degrees + 11.25) / 22.5)) % 16;
        return directions[index];
    }

    private static String condition(int code) {
        if (code == 0) return "Clear";
        if (code == 1) return "Mainly clear";
        if (code == 2) return "Partly cloudy";
        if (code == 3) return "Overcast";
        if (code == 45 || code == 48) return "Fog";
        if (code >= 51 && code <= 57) return "Drizzle";
        if (code >= 61 && code <= 67) return "Rain";
        if (code >= 71 && code <= 77) return "Snow";
        if (code >= 80 && code <= 82) return "Rain showers";
        if (code == 85 || code == 86) return "Snow showers";
        if (code == 95 || code == 96 || code == 99) return "Thunderstorm";
        return "Unknown";
    }

    private static String icon(int code, boolean day) {
        if (code == 0) return day ? "☀️" : "🌙";
        if (code == 1) return day ? "🌤️" : "☁️";
        if (code == 2) return "⛅";
        if (code == 3) return "☁️";
        if (code == 45 || code == 48) return "🌫️";
        if (code >= 51 && code <= 57) return "🌦️";
        if (code >= 61 && code <= 67) return "🌧️";
        if (code >= 71 && code <= 77) return "❄️";
        if (code >= 80 && code <= 82) return "🌧️";
        if (code == 85 || code == 86) return "🌨️";
        if (code == 95 || code == 96 || code == 99) return "⛈️";
        return "🌡️";
    }

    private static void notifyUpdated(Context context) {
        Intent intent = new Intent(ACTION_WEATHER_UPDATED)
                .setPackage(context.getPackageName());
        context.sendBroadcast(intent);
    }
}
