package com.oneul.shareroom.ai.application;

import java.time.DateTimeException;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Keep a proposed deadline only when one source clause binds it to the requested task.
 * If the model paraphrased the title or the clause is ambiguous, ask the person to confirm. */
final class DeadlineEvidence {
    private DeadlineEvidence() {}

    private static final List<String> HOURS = List.of("", "한", "두", "세", "네", "다섯", "여섯",
            "일곱", "여덟", "아홉", "열", "열한", "열두");
    private static final Pattern TIME = Pattern.compile(
            "(?<!\\d)(?:(오전|오후)\\s*)?(?:(\\d{1,2}):(\\d{2})(?!\\d)|"
            + "(\\d{1,2}|열두|열한|여덟|아홉|일곱|여섯|다섯|네|세|두|한|열)\\s*시(?!간)(?:\\s*(반|\\d{1,2}\\s*분))?"
            + "|(정오|자정))");
    private static final Pattern CLAUSE = Pattern.compile("[,，;。!?\\r\\n]|\\.(?!\\d)");
    private static final Pattern DEADLINE = Pattern.compile("까지|마감|기한|데드라인|\\b(?:by|due|deadline)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    static boolean supports(JsonNode item, String quote, String memo, String transcript,
            List<Map<String, Object>> sources) {
        if (quote.isBlank() || quote.length() > 320) return false;
        String title = item.path("title").asString("").strip();
        if (title.length() > 240) return false;
        LocalTime proposed;
        try {
            proposed = OffsetDateTime.parse(item.path("dueAt").asString("")).atZoneSameInstant(SEOUL).toLocalTime();
        } catch (DateTimeException invalid) {
            return false;
        }
        List<String> texts = new ArrayList<>();
        texts.add(memo);
        if (transcript != null) texts.add(transcript);
        for (var source : sources) {
            if (source.get("body") instanceof String body) texts.add(body);
            if (source.get("text") instanceof String text) texts.add(text);
        }
        String match = null;
        for (String text : texts) {
            if (text.isBlank()) continue;
            for (String clause : CLAUSE.split(text)) {
                if (clause.isBlank()) continue;
                int index = clause.indexOf(title);
                if (index < 0) continue;
                if (match != null || (!title.isEmpty() && clause.indexOf(title, index + title.length()) >= 0))
                    return false;
                match = clause;
            }
        }
        if (match == null || !match.contains(quote) || !DEADLINE.matcher(match).find()) return false;
        // Parse the whole clause. A substring such as "5시" inside "15시", or a quote
        // dropping "오후" or the minutes, cannot establish a different point in time.
        return agrees(match, proposed) && agrees(quote, proposed);
    }

    private static boolean agrees(String value, LocalTime proposed) {
        Matcher m = TIME.matcher(value);
        if (!m.find()) return false;
        int hour, minute = 0;
        if (m.group(6) != null) {
            hour = "정오".equals(m.group(6)) ? 12 : 0;
        } else if (m.group(2) != null) {
            hour = Integer.parseInt(m.group(2));
            minute = Integer.parseInt(m.group(3));
        } else {
            hour = HOURS.indexOf(m.group(4));
            if (hour < 0) hour = Integer.parseInt(m.group(4));
            if (m.group(5) != null)
                minute = "반".equals(m.group(5)) ? 30 : Integer.parseInt(m.group(5).replace("분","").strip());
        }
        if (m.group(1) != null) {
            if (hour < 1 || hour > 12) return false;
            hour = hour % 12 + ("오후".equals(m.group(1)) ? 12 : 0);
        }
        return hour == proposed.getHour() && minute == proposed.getMinute()
                && proposed.getSecond() == 0 && proposed.getNano() == 0 && !m.find();
    }
}
