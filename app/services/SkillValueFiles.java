package services;

import agents.SkillFrontmatter;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.error.YAMLException;
import utils.SecretRedactor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * How the vault converter (JF-410) reads a file of values: a skill's {@code credentials/} file, or a file outside that
 * folder holding values and nothing else. It names each value as the operator ruled on JF-410: a {@code NAME=value} or
 * {@code NAME: value} line by its name, a top-level JSON or YAML key by the key, prefixed with the file's stem unless
 * the stem is {@code config}, {@code credentials} or {@code secrets}, and a file with no plain top-level value (string,
 * number or boolean) as one whole value named after the file. A nested key beside plain ones is one value holding its
 * JSON. The values are read only to tell a secret from a setting and one file's value from another's; none is returned
 * to a caller that writes or logs.
 */
final class SkillValueFiles {

    private SkillValueFiles() {}

    /**
     * One value a file holds: the name it is declared under, the key or line that gave it ({@code null} for the whole
     * file), and the value itself, which the converter only compares and classifies.
     */
    record Value(String name, @Nullable String key, String value) {}

    private static final Set<String> GENERIC_STEMS = Set.of("CONFIG", "CREDENTIALS", "SECRETS");
    /** A colon separates only before a space or the line's end, so a URL or a user:password pair is no assignment. */
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "\\s*+(?:export\\s++)?([A-Za-z_][\\w.-]{0,127}+)\\s*+(=|:(?=\\s|$))\\s*+(.*?)\\s*+");
    /** Prose and markup: outside credentials/ such a file keeps its text, each key in it replaced by its name. */
    private static final Set<String> DOCUMENT_EXTENSIONS = Set.of(".md", ".markdown", ".mdx", ".rst", ".adoc", ".html",
            ".htm", ".tex", ".org");
    /** Files whose {@code NAME: value} lines are values; anywhere else such a line is a label in prose, as "Run:" is. */
    private static final Set<String> COLON_EXTENSIONS = Set.of(".yaml", ".yml", ".properties");
    private static final Gson GSON = new Gson();
    private static final Pattern CAMEL = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])");
    private static final Pattern NOT_NAME = Pattern.compile("[^A-Z0-9]++");
    private static final int MAX_NAME = 64;

    /**
     * Name parts that mark a value as a setting, an address or an identifier rather than something that signs in (the
     * table in skill-creator's {@code references/secrets.md}). A name only one of these ends in is a setting, unless
     * {@link SkillSecrets#looksLikeCredential} reads it as a key or its value has a key's shape.
     */
    private static final Set<String> SETTING_PARTS = Set.of("URL", "URI", "HOST", "HOSTNAME", "PORT", "ADDRESS", "ADDR",
            "ENDPOINT", "DOMAIN", "BASE", "USER", "USERNAME", "LOGIN", "EMAIL", "MAIL", "ACCOUNT", "TENANT", "ORG",
            "ORGANIZATION", "WORKSPACE", "PROJECT", "TEAM", "REGION", "ZONE", "FOLDER", "PATH", "DIR", "DIRECTORY",
            "BUCKET", "DATABASE", "DB", "CHANNEL", "LOCALE", "TIMEZONE", "TZ", "UNITS", "UNIT", "LANGUAGE", "LANG", "ID",
            "MODEL", "VERSION", "CITY", "COUNTRY", "CURRENCY");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}+@[^@\\s]{1,255}+\\.[A-Za-z]{2,24}+");

    /**
     * The values {@code text}, the file at {@code path}, holds: a JSON object's or a YAML mapping's top-level keys,
     * each plain or nested, or the whole file when no key holds a plain value; the {@code NAME=value} lines of a file
     * made of nothing else; otherwise the whole file, trimmed. Empty when the file holds nothing.
     */
    static List<Value> read(String path, String text) {
        var stem = stem(path);
        var stripped = text.strip();
        if (stripped.isEmpty()) return List.of();
        if (isJson(path, stripped)) {
            try {
                var parsed = JsonParser.parseString(stripped);
                return parsed.isJsonObject() ? objectValues(path, stem, parsed.getAsJsonObject(), stripped)
                        : List.of(new Value(wholeFileName(path), null, stripped));
            } catch (JsonParseException _) {
                // read some other way
            }
        }
        if (isYaml(path)) {
            var mapping = yamlMapping(text);
            if (mapping != null) return objectValues(path, stem, mapping, stripped);
        }
        var assignments = assignments(text, Colons.ANY);
        if (assignments != null) return assignments;
        return List.of(new Value(wholeFileName(path), null, stripped));
    }

    /**
     * Whether {@code text} holds values and nothing else, so removing it loses nothing but the values. A document never
     * does: what it says around a key is kept, and the key replaced by its name.
     */
    static boolean onlyValues(String path, String text) {
        var stripped = text.strip();
        if (stripped.isEmpty() || isDocument(path)) return false;
        if (isJson(path, stripped)) {
            try {
                var parsed = JsonParser.parseString(stripped);
                return parsed.isJsonObject() && flat(parsed.getAsJsonObject());
            } catch (JsonParseException _) {
                return false;
            }
        }
        if (isYaml(path)) {
            var mapping = yamlMapping(text);
            return mapping != null && flat(mapping);
        }
        var lower = path.toLowerCase(Locale.ROOT);
        boolean colons = COLON_EXTENSIONS.stream().anyMatch(lower::endsWith);
        return assignments(text, colons ? Colons.VALUED : Colons.NONE) != null
                || stripped.lines().count() == 1 && !stripped.contains(" ");
    }

    /**
     * Whether {@code text} is a JSON document or a YAML mapping, nested or not: a file the converter reads as values
     * when the redactor flags one in it, since a config file's password can sit in any of its blocks.
     */
    static boolean isStructured(String path, String text) {
        var stripped = text.strip();
        if (stripped.isEmpty() || isDocument(path)) return false;
        if (isJson(path, stripped)) {
            try {
                var parsed = JsonParser.parseString(stripped);
                return parsed.isJsonObject() || parsed.isJsonArray();
            } catch (JsonParseException _) {
                return false;
            }
        }
        return isYaml(path) && yamlMapping(text) != null;
    }

    /** Whether {@code path} names prose or markup by its extension. */
    static boolean isDocument(String path) {
        var lower = path.toLowerCase(Locale.ROOT);
        return DOCUMENT_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    private static boolean isJson(String path, String stripped) {
        return path.toLowerCase(Locale.ROOT).endsWith(".json") || stripped.startsWith("{");
    }

    private static boolean isYaml(String path) {
        var lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".yaml") || lower.endsWith(".yml");
    }

    /**
     * An object's values by top-level key, a nested one as its JSON, or the whole file ({@code text}) when no key
     * holds a plain value. A null is no value, so its key is not declared.
     */
    private static List<Value> objectValues(String path, String stem, JsonObject object, String text) {
        var keys = object.entrySet().stream().filter(e -> !e.getValue().isJsonNull()).toList();
        if (keys.isEmpty()) return List.of();
        if (keys.stream().noneMatch(e -> e.getValue().isJsonPrimitive())) {
            return List.of(new Value(wholeFileName(path), null, text));
        }
        var out = new ArrayList<Value>();
        for (var entry : keys) {
            out.add(new Value(keyName(stem, entry.getKey()), entry.getKey(), valueOf(entry.getValue())));
        }
        return out;
    }

    private static String valueOf(JsonElement v) {
        return v.isJsonPrimitive() ? v.getAsString() : v.toString();
    }

    private static boolean flat(JsonObject object) {
        if (object.isEmpty()) return false;
        for (var entry : object.entrySet()) {
            if (!entry.getValue().isJsonPrimitive() && !entry.getValue().isJsonNull()) return false;
        }
        return true;
    }

    /**
     * A YAML document's top-level mapping as JSON, so a block scalar is its text and a nested key its JSON, or null
     * when the text is no single mapping. It loads as SKILL.md's front matter does, every scalar a string: YAML 1.1
     * would read {@code no} as false and {@code 1.10} as 1.1.
     */
    private static @Nullable JsonObject yamlMapping(String text) {
        Object root;
        try {
            root = SkillFrontmatter.loader().load(text);
        } catch (YAMLException _) {
            return null;
        }
        if (!(root instanceof Map<?, ?> mapping)) return null;
        var tree = GSON.toJsonTree(mapping);
        return tree.isJsonObject() ? tree.getAsJsonObject() : null;
    }

    /**
     * Which {@code NAME: value} lines are assignments: any in a credentials file, only those with a value in a YAML or
     * properties file, and none in another file, where "Run:" is a label in prose.
     */
    private enum Colons { ANY, VALUED, NONE }

    /** Each {@code NAME=value} line by its name, or null when a line that is not blank or a comment is no such line. */
    private static @Nullable List<Value> assignments(String text, Colons colons) {
        var out = new ArrayList<Value>();
        for (var line : text.split("\\R")) {
            var trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) continue;
            var m = ASSIGNMENT.matcher(line);
            if (!m.matches()) return null;
            boolean colon = m.group(2).equals(":");
            if (colon && (colons == Colons.NONE || colons == Colons.VALUED && m.group(3).isEmpty())) return null;
            out.add(new Value(name(m.group(1)), m.group(1), unquote(m.group(3))));
        }
        return out.isEmpty() ? null : out;
    }

    private static String unquote(String value) {
        var v = value.strip();
        if (v.length() >= 2 && (v.charAt(0) == '"' || v.charAt(0) == '\'') && v.charAt(v.length() - 1) == v.charAt(0)) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }

    /**
     * A top-level key's name: the key as a name, after the file's stem unless the stem is a generic one or the key
     * already starts with it, so two files' {@code api_key} do not both become {@code API_KEY}.
     */
    static String keyName(String stem, String key) {
        var base = name(key);
        var prefix = name(stem);
        if (prefix.isEmpty() || GENERIC_STEMS.contains(prefix) || base.equals(prefix) || base.startsWith(prefix + "_")) {
            return valid(base, prefix);
        }
        return valid(prefix + "_" + base, prefix);
    }

    /** A whole-value file's name: its stem as a name, {@code webhook-signing-secret.txt} giving WEBHOOK_SIGNING_SECRET. */
    static String wholeFileName(String path) {
        return valid(name(stem(path)), "");
    }

    /** {@code text} as a secret name: camel case split, upper case, every other character an underscore. */
    static String name(String text) {
        var split = CAMEL.matcher(text).replaceAll("_").toUpperCase(Locale.ROOT);
        var cleaned = NOT_NAME.matcher(split).replaceAll("_");
        cleaned = cleaned.replaceAll("^_++|_++$", "");
        return cleaned.length() > MAX_NAME ? cleaned.substring(0, MAX_NAME).replaceAll("_++$", "") : cleaned;
    }

    /**
     * {@code name}, or a form of it the store takes: one that starts with a digit or is a name the environment uses
     * gets the file's stem in front, and failing that {@code SKILL_}.
     */
    static String valid(String name, String prefix) {
        if (!name.isEmpty() && SkillSecrets.nameRejection(name) == null) return name;
        if (!prefix.isEmpty() && !name.isEmpty()) {
            var withPrefix = name(prefix + "_" + name);
            if (SkillSecrets.nameRejection(withPrefix) == null) return withPrefix;
        }
        var fallback = name("SKILL_" + (name.isEmpty() ? "VALUE" : name));
        return SkillSecrets.nameRejection(fallback) == null ? fallback : "SKILL_VALUE";
    }

    /** The file name without its folders and its last extension; a dot file keeps its name. */
    static String stem(String path) {
        var file = path.substring(path.lastIndexOf('/') + 1);
        int dot = file.lastIndexOf('.');
        return dot > 0 ? file.substring(0, dot) : file.replaceFirst("^\\.", "");
    }

    /**
     * Whether {@code name}, holding {@code value}, is a setting: an address, a user name or an identifier anyone may
     * see. A name that reads as a key, or a value with a key's shape, is a secret, and so is anything left in doubt,
     * since a secret can hold any value while a setting is shown in clear and reaches every command.
     */
    static boolean isSetting(String name, String value) {
        if (SkillSecrets.looksLikeCredential(name)) return false;
        var v = value.strip();
        // A structured value, JSON or a YAML block holding it, can carry a key anywhere inside it.
        if (v.startsWith("{") || v.startsWith("[")) return false;
        var parts = List.of(name.split("_"));
        // A webhook's address carries its token in the path.
        if (parts.contains("WEBHOOK") || parts.contains("HOOK")) return false;
        if (!v.isEmpty() && (!SecretRedactor.redactShapes(v).equals(v) || looksRandom(v))) return false;
        if (SETTING_PARTS.contains(parts.getLast())) return true;
        return EMAIL.matcher(v).matches();
    }

    /** A run longer than 24 characters that mixes letters and digits reads as a key, not a word or an address. */
    private static boolean looksRandom(String value) {
        for (var part : value.split("[^A-Za-z0-9]+")) {
            if (part.length() > 24 && part.chars().anyMatch(Character::isLetter) && part.chars().anyMatch(Character::isDigit)) {
                return true;
            }
        }
        return false;
    }
}
