package com.prismpod.filament;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;

/** Optional, user-configured chat completion transport. */
final class ConversationEndpoint {
    record Message(String role, String text) {}
    record Settings(URL url, String model, String apiKey) {
        static Settings parse(String address, String model, String key) {
            try {
                URI uri = URI.create(address.trim());
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                        || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                        || uri.getRawQuery() != null || model.trim().isEmpty() || key.indexOf('\n') >= 0
                        || key.indexOf('\r') >= 0) {
                    throw new IllegalArgumentException();
                }
                String endpoint = uri.toASCIIString();
                if (endpoint.endsWith("/")) endpoint = endpoint.substring(0, endpoint.length() - 1);
                if (!endpoint.endsWith("/chat/completions")) endpoint += "/chat/completions";
                return new Settings(URI.create(endpoint).toURL(), model.trim(), key.trim());
            } catch (IOException | IllegalArgumentException invalid) {
                throw new IllegalArgumentException("请填写 HTTPS 接口地址和模型名称。", invalid);
            }
        }
    }

    static final class Call {
        private final Settings settings;
        private volatile HttpsURLConnection connection;
        private volatile boolean cancelled;

        Call(Settings settings) {
            this.settings = settings;
        }

        String reply(String person, List<Message> history) throws IOException, JSONException {
            JSONObject payload = new JSONObject();
            payload.put("model", settings.model);
            JSONArray messages = new JSONArray();
            messages.put(message("system", "你是全息展箱里的虚拟伙伴 " + person
                    + "。使用简体中文自然回复，简短清楚，适合直接读出。"));
            for (Message line : history) messages.put(message(line.role, line.text));
            payload.put("messages", messages);
            payload.put("stream", false);
            byte[] request = payload.toString().getBytes(StandardCharsets.UTF_8);
            HttpsURLConnection http = (HttpsURLConnection) settings.url.openConnection();
            connection = http;
            try {
                if (cancelled) throw new IOException("对话已取消。");
                http.setConnectTimeout(12_000);
                http.setReadTimeout(20_000);
                http.setInstanceFollowRedirects(false);
                http.setRequestMethod("POST");
                http.setDoOutput(true);
                http.setFixedLengthStreamingMode(request.length);
                http.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                http.setRequestProperty("Accept", "application/json");
                if (!settings.apiKey.isEmpty()) http.setRequestProperty("Authorization", "Bearer " + settings.apiKey);
                try (OutputStream stream = http.getOutputStream()) {
                    stream.write(request);
                }
                int status = http.getResponseCode();
                if (status == 401 || status == 403) throw new IOException("服务拒绝了密钥，请检查 AI 服务设置。");
                if (status == 429) throw new IOException("服务请求过多，请稍后再试。");
                if (status < 200 || status >= 300) throw new IOException("AI 服务返回错误 " + status + "。");
                try (InputStream stream = http.getInputStream()) {
                    JSONObject response = new JSONObject(readReply(stream));
                    String text = response.getJSONArray("choices").getJSONObject(0)
                            .getJSONObject("message").getString("content").trim();
                    if (text.isEmpty() || "null".equals(text)) throw new IOException("AI 服务返回了空回复。");
                    return text.length() > 4000 ? text.substring(0, 4000) : text;
                }
            } finally {
                connection = null;
                http.disconnect();
            }
        }

        void cancel() {
            cancelled = true;
            HttpsURLConnection active = connection;
            if (active != null) active.disconnect();
        }

        private static JSONObject message(String role, String text) throws JSONException {
            JSONObject message = new JSONObject();
            message.put("role", role);
            message.put("content", text);
            return message;
        }

        private static String readReply(InputStream stream) throws IOException {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int count; (count = stream.read(buffer)) != -1;) {
                if (result.size() + count > 256 * 1024) throw new IOException("AI 回复超过可读取范围。");
                result.write(buffer, 0, count);
            }
            return new String(result.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
