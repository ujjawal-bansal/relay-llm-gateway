package dev.relay.service;

import java.util.*;
import java.util.regex.*;

final class Privacy {
  private static final Pattern PII =
      Pattern.compile(
          "(?i)(?<![\\p{L}0-9._%+-])[\\p{L}0-9._%+-]++@[\\p{L}0-9.-]+\\.[a-z]{2,}|"
              + "\\b[A-Z]{5}\\d{4}[A-Z]\\b|(?<!\\d)(?:\\d[ -]?){12,18}\\d(?!\\d)|"
              + "(?<!\\d)\\d{4}[ -]?\\d{4}[ -]?\\d{4}(?!\\d)|"
              + "(?<!\\d)(?:\\+?\\d{1,3}[ .-]?)?\\d{5}[ .-]?\\d{5}(?!\\d)|"
              + "(?<!\\d)(?:\\+?\\d{1,3}[ .-]?)?\\(?\\d{2,5}\\)?[ .-]?\\d{3,5}[ .-]?\\d{4}(?!\\d)");
  private final Map<String, String> values = new LinkedHashMap<>();
  private String prefix;
  private String tail = "";

  String hide(String s) {
    return PII.matcher(s)
        .replaceAll(
            m -> {
              if (prefix == null)
                prefix = "[[PII_" + UUID.randomUUID().toString().substring(0, 8) + "_";
              String key = prefix + values.size() + "]]";
              values.put(key, m.group());
              return key;
            });
  }

  int count() {
    return values.size();
  }

  // Hold only the suffix which might start a placeholder in the next provider frame.
  String restore(String chunk, boolean end) {
    if (values.isEmpty()) return chunk;
    String text = tail + chunk;
    tail = "";
    if (!end) {
      int start = text.lastIndexOf(prefix);
      if (start >= 0 && text.length() - start < 30 && !text.substring(start).contains("]]")) {
        tail = text.substring(start);
      } else {
        for (int i = Math.min(text.length(), prefix.length() - 1); i > 0; i--) {
          if (text.endsWith(prefix.substring(0, i))) {
            tail = text.substring(text.length() - i);
            break;
          }
        }
      }
      text = text.substring(0, text.length() - tail.length());
    }
    if (!text.contains(prefix)) return text;
    for (var kv : values.entrySet()) text = text.replace(kv.getKey(), kv.getValue());
    return text;
  }

  static String scrub(String s) {
    return PII.matcher(s).replaceAll("[REDACTED]");
  }
}
