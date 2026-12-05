package dev.squaddesktop.shared;

import java.util.*;
import java.util.regex.Pattern;

/** Redação antes de exportar diagnósticos. Referências de credenciais são preservadas, valores nunca são necessários. */
public final class SecretRedactor {
    private static final Pattern KEY=Pattern.compile("(?i)(.*(password|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|authorization|cookie|credential).*|token|key|.*[_-]token)",Pattern.CASE_INSENSITIVE);
    private static final Pattern VALUE=Pattern.compile("(?i)(Bearer\\s+[^\\s\"']+|\\bsk-[A-Za-z0-9_-]{12,}|\\bgh[pousr]_[A-Za-z0-9_]{16,}|\\bAKIA[A-Z0-9]{16}\\b|(?:api[_-]?key|access[_-]?token|password|secret)\\s*[=:]\\s*[^\\s,;\"'}]+)");
    private static final Pattern JSON_VALUE=Pattern.compile("(?i)(\"(?:password|secret|api[_-]?key|token|access[_-]?token|refresh[_-]?token|authorization|cookie)\"\\s*:\\s*\")([^\"]*)(\")");
    private SecretRedactor() { }
    public static String text(String text) {return text==null?null:JSON_VALUE.matcher(VALUE.matcher(text).replaceAll("[REDACTED]")).replaceAll("$1[REDACTED]$3");}
    public static Object redact(Object value) {
        if(value instanceof Map<?,?> map) {
            var out=new LinkedHashMap<String,Object>();
            map.forEach((k,v)->{String key=String.valueOf(k);boolean reference=key.toLowerCase(Locale.ROOT).endsWith("ref") || key.toLowerCase(Locale.ROOT).endsWith("refs") || v instanceof String s && s.matches("\\$\\{[A-Z_][A-Z0-9_]*}");out.put(key,KEY.matcher(key).matches() && !reference?"[REDACTED]":redact(v));});return out;
        }
        if(value instanceof List<?> list) return list.stream().map(SecretRedactor::redact).toList();
        if(value instanceof String text) return text(text);
        return value;
    }
}
