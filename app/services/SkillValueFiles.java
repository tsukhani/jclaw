package services;

import agents.SkillFrontmatter;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import utils.GsonHolder;
import utils.SecretRedactor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * How the vault converter (JF-410) reads a file of values: a skill's {@code credentials/} file, or a file outside that
 * folder holding values and nothing else. It names each value as the operator ruled on JF-410: a {@code NAME=value} or
 * {@code NAME: value} line by its name, with its section in front where two sections of an INI or TOML file share it,
 * a top-level JSON or YAML key by the key, prefixed with the file's stem unless the stem is {@code config},
 * {@code credentials} or {@code secrets}, and a file with no plain top-level value (string, number or boolean), or
 * whose key, section or name is itself a value, as one whole value named after the file. A nested key beside plain
 * ones is one value holding its JSON. A file whose own name is a value names nothing and is shown masked
 * ({@link #shown}). The values are read only to tell a secret from a setting and one file's value from another's; none
 * is returned to a caller that writes or logs.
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
    private static final Set<String> XML_EXTENSIONS = Set.of(".xml", ".pom", ".config", ".csproj", ".resx", ".nuspec",
            ".plist", ".xaml", ".wsdl", ".xsd", ".xsl", ".xslt");
    private static final Pattern XML_DECLARATION = Pattern.compile("\\uFEFF?+\\s*+<\\?xml\\s");
    /** Files whose {@code NAME: value} lines are values; anywhere else such a line is a label in prose, as "Run:" is. */
    private static final Set<String> COLON_EXTENSIONS = Set.of(".yaml", ".yml", ".properties");
    /** Files of {@code [section]}s whose comments may start with {@code ;}: INI, MySQL's option files and TOML. */
    private static final Set<String> SECTIONED_EXTENSIONS = Set.of(".ini", ".cfg", ".conf", ".cnf", ".toml");
    /** An INI or TOML section header, {@code [db]}, {@code [backup.api]} or a TOML array's {@code [[servers]]}. */
    private static final Pattern SECTION = Pattern.compile("\\[\\[?+([^\\[\\]]{1,128}+)]]?+");
    /** An Ansible inventory's group header naming its variables or its child groups, as {@code [web:vars]}. */
    private static final Pattern INVENTORY_GROUP = Pattern.compile("\\[[^\\[\\]:]{1,128}+:(?:vars|children)]");
    /** The group Ansible puts the hosts an inventory lists before its first group in. */
    private static final String UNGROUPED = "ungrouped";
    /** A range of an inventory's hosts, as {@code [01:50]}, {@code [a:f]} or, with a step, {@code [01:50:2]}. */
    private static final String HOST_RANGE = "\\[[A-Za-z0-9]*+:[A-Za-z0-9]++(?::\\d++)?+]";
    /**
     * An option a section names with no value, as mysqldump's {@code quick} in MySQL's option files, or a host in an
     * Ansible inventory's group, by name, by a range of names, as {@code web[01:03].example.com}, or by address, and
     * with its port, as {@code 10.0.0.6:2222}: a flag.
     */
    private static final Pattern BARE_OPTION = Pattern.compile("(?:\\w|" + HOST_RANGE + ")(?:[\\w.-]|" + HOST_RANGE
            + "){0,127}+(?::\\d{1,5}+)?+");
    private static final String DOUBLE_QUOTED_TEXT = "(?:[^\"\\\\]|\\\\.)*+";
    private static final String SINGLE_QUOTED_TEXT = "[^']*+";
    private static final String WORD_END = "(?=\\s|$)";
    /**
     * A variable an inventory's host line sets, as {@code ansible_port=2222} or {@code ansible_password="a b c"}:
     * Ansible splits the line as a shell would, so a value is one word or the whole text of its quotes, a backslash
     * escaping the character after it outside single quotes, and a word quoting only part of itself, as
     * {@code pa"ss wo"rd}, is one word, quotes and all.
     */
    private static final Pattern HOST_VARIABLE = Pattern.compile("([A-Za-z_]\\w{0,127}+)=(?:"
            + "\"(" + DOUBLE_QUOTED_TEXT + ")\"" + WORD_END + "|'(" + SINGLE_QUOTED_TEXT + ")'" + WORD_END
            + "|((?:[^\\s\"'\\\\]|\\\\.|\"" + DOUBLE_QUOTED_TEXT + "\"|'" + SINGLE_QUOTED_TEXT + "')*+))");
    /** A host with variables set on its line, and the comment Ansible allows after them. */
    private static final Pattern HOST_LINE = Pattern.compile(
            BARE_OPTION.pattern() + "((?:\\s++" + HOST_VARIABLE.pattern() + ")++)\\s*+(?:#.*+)?+");
    /**
     * The stems of the files of named values comment 17431 names (config.json, settings.yaml), alone or before a
     * qualifier such as {@code config.local}: such a file is read into the vault whatever its values look like.
     */
    private static final Pattern VALUES_STEM = Pattern.compile("(?i)(?:config|settings|secrets?+|credentials?+)(?:[._-].*+)?");
    /**
     * The formats such a file comes in, MySQL's .cnf among them. Not XML: a Jenkins job's, Cordova's or Android's
     * config.xml or settings.xml holds no value, so one counts only when it holds a credential, as Maven's does.
     */
    private static final Set<String> VALUES_EXTENSIONS = Set.of(".json", ".yaml", ".yml", ".properties", ".ini", ".toml",
            ".cfg", ".conf", ".cnf");
    /**
     * What a backup adds to the name of the file it copies, as {@code password.txt.bak} or {@code config.json.old}:
     * such a file is read as its original, since it holds what the original held.
     */
    private static final Pattern BACKUP_SUFFIX = Pattern.compile(
            "(?i)(?:\\.(?:bak|backup|old|orig|save|sav|tmp)\\d*+)++$");
    /**
     * Those, or a bare number as logrotate numbers its copies ({@code password.txt.1}), which counts only where the
     * name before it counts on its own: a man page's {@code ls.1} and a library's {@code libfoo.so.1} keep theirs.
     */
    private static final Pattern NUMBERED_BACKUP_SUFFIX = Pattern.compile(
            "(?i)(?:\\.(?:(?:bak|backup|old|orig|save|sav|tmp)\\d*+|\\d++))++$");
    /**
     * The last word of a name that makes a text file a values file by its name alone, as {@code db_password.txt},
     * {@code github-token} or {@code api_key} do: the redactor leaves a password of letters and digits unmasked, so the
     * name is what catches it. Only the last word counts, so {@code token_prices.csv}, {@code token-limits.txt} and
     * {@code password_reset_email.txt} are data and prose. Narrower than {@link SkillSecrets#looksLikeCredential},
     * which also reads AUTHORS, {@code tokenizer.json} and a design system's {@code tokens.json} as keys; a file of
     * plural tokens is left to the check of what it holds.
     */
    private static final Pattern CREDENTIAL_LAST_WORD = Pattern.compile("[A-Z0-9]*PASSWORDS?|PASSWD|PASSPHRASE|PWD"
            + "|[A-Z0-9]*TOKEN|SECRETS?|CREDENTIALS?|CREDS|COOKIES?");
    /** The kinds of key a name's last word can be, alone or after its kind: {@code apikey}, {@code ssh-key}. */
    private static final String KEY_KINDS = "API|ACCESS|SECRET|PRIVATE|SIGNING|MASTER|ENCRYPTION|LICENSE|DEPLOY|SSH|GPG|PGP";
    private static final Pattern KEY_WORD = Pattern.compile("(?:" + KEY_KINDS + ")?KEYS?");
    private static final Pattern KEY_KIND = Pattern.compile(KEY_KINDS);
    /** Words that name a credential only as the whole name: {@code auth.json}, but not {@code second_pass.txt}. */
    private static final Set<String> CREDENTIAL_WHOLE_NAMES = Set.of("PASS", "AUTH");
    /** Text formats such a file comes in; a document or a script named so is prose or code, not a value. */
    private static final Set<String> CREDENTIAL_EXTENSIONS = Set.of("", ".txt", ".text", ".json", ".yaml", ".yml",
            ".properties", ".ini", ".toml", ".cfg", ".conf", ".cnf", ".pem");
    /**
     * Tables, named for a credential as a text file is (comment 17482: any text extension), but for one named only
     * {@code keys}, which in a table is a list of keyboard shortcuts or a key column's data more often than a key.
     */
    private static final Set<String> TABLE_EXTENSIONS = Set.of(".csv", ".tsv", ".xml", ".dat");
    private static final Set<String> BARE_KEYS = Set.of("KEY", "KEYS");
    /** Files a tool keeps its sign-in in, by name. */
    private static final Set<String> CREDENTIAL_FILES = Set.of(".netrc", "_netrc", ".pgpass", ".git-credentials",
            ".pypirc");
    /** The folders AWS's and kubectl's {@code config} sits in: anywhere else a {@code config} is ssh's or another's. */
    private static final Set<String> SIGN_IN_CONFIG_FOLDERS = Set.of("aws", ".aws", "kube", ".kube");
    private static final Pattern UUID = Pattern.compile(
            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    /** A PuTTY key's first line: the key is text the redactor has no shape for. */
    static final String PUTTY_KEY = "PuTTY-User-Key-File-";
    private static final Pattern CAMEL = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])");
    private static final Pattern NOT_NAME = Pattern.compile("[^A-Z0-9]++");
    private static final Pattern LEADING_UNDERSCORES = Pattern.compile("^_++");
    private static final Pattern TRAILING_UNDERSCORES = Pattern.compile("_++$");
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
     * made of nothing else; otherwise, a file holding flags among them included, the whole file, trimmed, so removing
     * it loses nothing. Empty when the file holds nothing.
     */
    static List<Value> read(String path, String text) {
        var stem = nameHoldsAValue(path) ? "" : stem(path);
        var stripped = text.strip();
        if (stripped.isEmpty()) return List.of();
        // Its header lines read as NAME: value, but the key is the whole file.
        if (stripped.startsWith(PUTTY_KEY)) return List.of(whole(path, stripped));
        if (isJson(path, stripped)) {
            try {
                var parsed = JsonParser.parseString(stripped);
                return parsed.isJsonObject() ? objectValues(path, stem, parsed.getAsJsonObject(), stripped)
                        : List.of(whole(path, stripped));
            } catch (JsonParseException _) {
                // read some other way
            }
        }
        if (isYaml(path)) {
            var mapping = yamlMapping(text);
            if (mapping != null) return objectValues(path, stem, mapping, stripped);
        }
        // A credentials file of sections, as AWS writes one, splits as an INI file does.
        var parsed = assignments(text, Colons.ANY, true, isSectioned(path, text), path);
        if (parsed != null && !parsed.flags()
                && parsed.values().stream().noneMatch(v -> keyHoldsAValue(Objects.requireNonNull(v.key())))) {
            return parsed.values();
        }
        return List.of(whole(path, stripped));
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
        var parsed = lines(path, text);
        return parsed != null && !parsed.flags() || stripped.lines().count() == 1 && !stripped.contains(" ");
    }

    /**
     * Whether {@code text} is a file of {@code [section]}s holding values and flags and nothing else, as a my.cnf with
     * mysqldump's {@code quick} or an Ansible inventory's hosts is: removing it would lose the flags, so it goes to
     * the vault only whole.
     */
    static boolean onlyValuesAndFlags(String path, String text) {
        if (text.isBlank() || isDocument(path)) return false;
        var parsed = lines(path, text);
        return parsed != null && parsed.flags();
    }

    /** {@code text}'s {@code NAME=value} lines as {@link #onlyValues} reads them, or null when it holds another line. */
    private static @Nullable Parsed lines(String path, String text) {
        var lower = lowerOriginal(path);
        boolean colons = COLON_EXTENSIONS.stream().anyMatch(lower::endsWith);
        boolean sectioned = isSectioned(path, text);
        return assignments(text, colons ? Colons.VALUED : Colons.NONE, sectioned, sectioned, path);
    }

    /**
     * Whether {@code path} names a file of named values: a {@code .env} ({@code .env.local}, {@code prod.env}); a
     * config, settings, secrets or credentials file of JSON, YAML, properties, INI or TOML, but for its schema; a
     * text file or a table whose name is, or ends in, a credential's word ({@code password.txt},
     * {@code github-token.json}, {@code api_key}, {@code password.csv}), a bare key counting only after its kind, and
     * in a table not alone; a file whose extension is such a word ({@code db.password}); or a file a tool keeps its
     * sign-in in ({@code .netrc}, {@code .pgpass}, {@code .git-credentials}, {@code .pypirc}, and a {@code config}
     * with no extension in an AWS or kubectl folder). A backup is read by the name of the file it copies.
     * The caller sets a template such as {@code .env.example} aside.
     */
    static boolean isNamedValuesFile(String path) {
        var name = lowerOriginal(path);
        if (name.equals(".env") || name.startsWith(".env.") || name.endsWith(".env")) return true;
        if (CREDENTIAL_FILES.contains(name)) return true;
        if (name.equals("config") && SIGN_IN_CONFIG_FOLDERS.contains(parentFolder(path).toLowerCase(Locale.ROOT))) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        var extension = dot > 0 ? name.substring(dot) : "";
        var stem = dot > 0 ? name.substring(0, dot) : name.replaceFirst("^\\.", "");
        // config.schema.json describes a config's keys and holds none of its values.
        if (stem.contains("schema")) return false;
        if (VALUES_EXTENSIONS.contains(extension) && VALUES_STEM.matcher(stem).matches()) return true;
        if (TABLE_EXTENSIONS.contains(extension)) return !BARE_KEYS.contains(name(stem)) && namesACredential(stem);
        if (credentialExtension(name)) return true;
        return CREDENTIAL_EXTENSIONS.contains(extension) && namesACredential(stem);
    }

    /**
     * Whether {@code path} is named as a file of values is, but in XML, as Maven's {@code settings.xml} or a
     * {@code config.xml} is: such a file holds values only when an element in it names a credential.
     */
    static boolean isNamedXmlValuesFile(String path) {
        var name = lowerOriginal(path);
        if (!name.endsWith(".xml")) return false;
        var stem = name.substring(0, name.length() - ".xml".length());
        return !stem.contains("schema") && VALUES_STEM.matcher(stem).matches();
    }

    /**
     * {@code path}'s file name with what a backup adds cut ({@code password.txt.bak} giving {@code password.txt}), so
     * a backup is read as the file it copies; a name that is nothing but such a suffix, as {@code .bak}, stays. A
     * bare number is cut too where the name before it is one a file of values or keys goes by.
     */
    static String original(String path) {
        int slash = path.lastIndexOf('/');
        var name = path.substring(slash + 1);
        var named = cut(name, BACKUP_SUFFIX);
        var numbered = cut(name, NUMBERED_BACKUP_SUFFIX);
        // isNamedValuesFile, isNamedXmlValuesFile and isKeyFileName call original() on numbered, which has nothing
        // left to cut, so this recurses once.
        if (numbered.length() < named.length() && namesValuesOrKeys(path.substring(0, slash + 1) + numbered)) {
            return numbered;
        }
        return named;
    }

    private static String cut(String name, Pattern suffix) {
        var m = suffix.matcher(name);
        return m.find() && m.start() > 0 ? name.substring(0, m.start()) : name;
    }

    /** Whether {@code path}'s own name is one a file of values or keys goes by. */
    private static boolean namesValuesOrKeys(String path) {
        return isNamedValuesFile(path) || isNamedXmlValuesFile(path) || SkillVaultConverter.isKeyFileName(path);
    }

    private static String lowerOriginal(String path) {
        return original(path).toLowerCase(Locale.ROOT);
    }

    /** Whether {@code name}'s last extension is a credential's word, as {@code db.password}'s is: part of its name. */
    private static boolean credentialExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 && namesACredential(name.substring(dot + 1));
    }

    private static boolean namesACredential(String stem) {
        var name = name(stem);
        if (CREDENTIAL_WHOLE_NAMES.contains(name)) return true;
        var words = name.split("_");
        var last = words[words.length - 1];
        if (CREDENTIAL_LAST_WORD.matcher(last).matches()) return true;
        if (!KEY_WORD.matcher(last).matches()) return false;
        // A bare key is a credential's only as the whole name or after its kind: hot_key.txt is a shortcut.
        boolean bare = last.equals("KEY") || last.equals("KEYS");
        return !bare || words.length == 1 || KEY_KIND.matcher(words[words.length - 2]).matches();
    }

    private static String parentFolder(String path) {
        int slash = path.lastIndexOf('/');
        if (slash < 0) return "";
        return path.substring(path.lastIndexOf('/', slash - 1) + 1, slash);
    }

    /**
     * Whether a key, a section or the name of a {@code NAME=value} line is itself a value, as a token used as a JSON
     * key is: it has a key's shape, holds a run of 20 or more letters and digits mixing both, or is a UUID. Such a key
     * can name nothing, since a name and its origin reach SKILL.md, so its file is one whole value. A password of
     * plain words used as a key is not caught: nothing tells it from a key's name.
     */
    static boolean keyHoldsAValue(String key) {
        return !SecretRedactor.redactShapes(key).equals(key) || SkillKeyFinder.holdsAKeyRun(key) || UUID.matcher(key).find();
    }

    /**
     * Whether the file name {@code path} ends in is itself a value, as {@code ghp_….txt} is, by
     * {@link #keyHoldsAValue}: such a name names none of the file's values, since a name reaches SKILL.md.
     */
    static boolean nameHoldsAValue(String path) {
        return keyHoldsAValue(path.substring(path.lastIndexOf('/') + 1));
    }

    /**
     * {@code path} as SKILL.md and a conversion's record give it: a file name that is itself a value is the
     * redactor's mask, extension and all, since a token can hold a dot, as a JWT does.
     */
    static String shown(String path) {
        return nameHoldsAValue(path) ? path.substring(0, path.lastIndexOf('/') + 1) + SecretRedactor.MASK : path;
    }

    /**
     * {@code text} with {@code path}'s file name masked wherever it appears, as {@link #shown} masks it, and its stem
     * too when the stem alone is a value: SKILL.md's own words can name a values file whose name is a token.
     */
    static String withNameMasked(String text, String path) {
        if (!nameHoldsAValue(path)) return text;
        var name = path.substring(path.lastIndexOf('/') + 1);
        var masked = text.replace(name, SecretRedactor.MASK);
        int dot = name.lastIndexOf('.');
        var stem = dot > 0 ? name.substring(0, dot) : "";
        return !stem.isEmpty() && keyHoldsAValue(stem) ? masked.replace(stem, SecretRedactor.MASK) : masked;
    }

    /**
     * Whether {@code text}, the file at {@code path}, is a file of {@code [section]}s: an INI file, an option file, an
     * inventory or TOML by its extension, or, with none, as Ansible's inventories often are ({@code hosts},
     * {@code production}), one that reads as an INI file setting a variable and opens with a section's header, as
     * configparser requires, or with a host of an {@link #ansibleInventory}. A README's prose reads as no INI line,
     * even below a {@code [link]} line, and headers over bare words, or bare words over a section, could as well be a
     * README's contents as an inventory's hosts: both stay documents.
     */
    static boolean isSectioned(String path, String text) {
        if (isSectioned(path)) return true;
        if (original(path).indexOf('.') >= 0) return false;
        return text.lines().map(String::strip)
                .filter(l -> !l.isEmpty() && !l.startsWith("#") && !l.startsWith(";") && !l.startsWith("!")).findFirst()
                .filter(l -> SECTION.matcher(l).matches() || ansibleInventory(text)
                        && (BARE_OPTION.matcher(l).matches() || hostVariables(l) != null)).isPresent()
                && assignments(text, Colons.NONE, true, true, path) != null;
    }

    /**
     * Whether {@code text} has groups and reads as an Ansible inventory's, whose hosts may come before its first group:
     * a host line sets variables, or a group's header names its vars or children. Neither is a MySQL option file's or
     * another INI file's, so a bare word before such a file's first section is still no line of it.
     */
    private static boolean ansibleInventory(String text) {
        var lines = text.lines().map(String::strip).toList();
        return lines.stream().anyMatch(l -> SECTION.matcher(l).matches())
                && lines.stream().anyMatch(l -> INVENTORY_GROUP.matcher(l).matches() || hostVariables(l) != null);
    }

    private static boolean isSectioned(String path) {
        var lower = lowerOriginal(path);
        return SECTIONED_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    /**
     * Whether {@code text} is a JSON document or a YAML mapping, nested or not: a file the converter reads as values
     * when the redactor flags a key in it, since a config file's password can sit in any of its blocks. One whose name
     * says it holds values ({@link #isNamedValuesFile}) is read as values whatever it holds.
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
        var lower = lowerOriginal(path);
        return DOCUMENT_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    /** Whether {@code text} is an XML file's: one of its formats by name, or any file opening with an XML declaration. */
    static boolean isXml(String path, String text) {
        var lower = lowerOriginal(path);
        return XML_EXTENSIONS.stream().anyMatch(lower::endsWith) || XML_DECLARATION.matcher(text).lookingAt();
    }

    private static boolean isJson(String path, String stripped) {
        return lowerOriginal(path).endsWith(".json") || stripped.startsWith("{");
    }

    private static boolean isYaml(String path) {
        var lower = lowerOriginal(path);
        return lower.endsWith(".yaml") || lower.endsWith(".yml");
    }

    /**
     * An object's values by top-level key, a nested one as its JSON, or the whole file ({@code text}) when no key
     * holds a plain value or a key is itself a value. A null is no value, so its key is not declared.
     */
    private static List<Value> objectValues(String path, String stem, JsonObject object, String text) {
        if (object.keySet().stream().anyMatch(SkillValueFiles::keyHoldsAValue)) return List.of(whole(path, text));
        var keys = object.entrySet().stream().filter(e -> !e.getValue().isJsonNull()).toList();
        if (keys.isEmpty()) return List.of();
        if (keys.stream().noneMatch(e -> e.getValue().isJsonPrimitive())) return List.of(whole(path, text));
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
        try {
            if (!(SkillFrontmatter.valuesLoader().load(text) instanceof Map<?, ?> mapping)) return null;
            var tree = GsonHolder.GSON.toJsonTree(mapping);
            return tree.isJsonObject() ? tree.getAsJsonObject() : null;
        } catch (RuntimeException _) {
            // An explicit tag still builds its type: "!!int hunter2" throws a NumberFormatException quoting the value,
            // and "!!float .nan" gives a NaN Gson refuses.
            return null;
        }
    }

    /**
     * Which {@code NAME: value} lines are assignments: any in a credentials file, only those with a value in a YAML or
     * properties file, and none in another file, where "Run:" is a label in prose.
     */
    private enum Colons {
        ANY, VALUED, NONE;

        boolean refuses(String value) {
            return this == NONE || this == VALUED && value.isEmpty();
        }
    }

    private record Assignment(@Nullable String section, String key, String value) {}

    /** A file's {@code NAME=value} lines, and whether it holds a flag beside them. */
    private record Parsed(List<Value> values, boolean flags) {}

    /**
     * Each {@code NAME=value} line by its name, or null when a line that is not blank, a comment or, where
     * {@code sections}, a section header, is no such line. Where {@code ini}, as in an INI-family file, a {@code ;}
     * starts a comment too and an option a section names alone is a flag, as is a host an inventory's section names
     * with variables set on its line, each of them a value, indented or not; an {@link #ansibleInventory}'s hosts
     * before its first group are its {@code ungrouped} group's. A key two sections share is named with its section in
     * front, {@code [api] key} giving API_KEY; its origin is the section and the key, {@code api.key}.
     */
    private static @Nullable Parsed assignments(String text, Colons colons, boolean sections, boolean ini,
                                                String path) {
        boolean indentedFlags = indentedFlags(text, path, ini);
        var found = new ArrayList<Assignment>();
        boolean flags = false;
        String section = ini && sections && ansibleInventory(text) ? UNGROUPED : null;
        for (var line : text.split("\\R")) {
            var trimmed = line.strip();
            if (blankOrComment(trimmed, ini)) continue;
            var header = SECTION.matcher(trimmed);
            if (sections && header.matches() && !header.group(1).isBlank()) {
                section = header.group(1).strip();
                continue;
            }
            if (ini && section != null && bareOption(line, trimmed, indentedFlags)) {
                flags = true;
                continue;
            }
            var m = ASSIGNMENT.matcher(line);
            if (!m.matches()) {
                if (!addHostVariables(found, ini, section, trimmed)) return null;
                flags = true;
                continue;
            }
            if (m.group(2).equals(":") && colons.refuses(m.group(3))) return null;
            found.add(new Assignment(section, m.group(1), unquote(m.group(3))));
        }
        if (found.isEmpty()) return null;
        return new Parsed(named(found), flags);
    }

    private static boolean blankOrComment(String trimmed, boolean ini) {
        return trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")
                || ini && trimmed.startsWith(";");
    }

    private static boolean bareOption(String line, String trimmed, boolean indentedFlags) {
        return BARE_OPTION.matcher(indentedFlags ? trimmed : line.stripTrailing()).matches();
    }

    /**
     * Whether an option a section names alone may be indented: MySQL strips the space before an option, as Ansible
     * does each line of an inventory, which a host line setting variables marks; configparser reads an indented line
     * as the value above it.
     */
    private static boolean indentedFlags(String text, String path, boolean ini) {
        return lowerOriginal(path).endsWith(".cnf")
                || ini && text.lines().anyMatch(l -> hostVariables(l.strip()) != null);
    }

    /**
     * Adds to {@code found} each variable {@code line} sets as a host line of an INI-family file's {@code section};
     * false when it is no such line.
     */
    private static boolean addHostVariables(List<Assignment> found, boolean ini, @Nullable String section,
                                            String line) {
        var variables = ini && section != null ? hostVariables(line) : null;
        if (variables == null) return false;
        for (var v : variables) found.add(new Assignment(section, v.name(), v.value()));
        return true;
    }

    /** A variable a host line sets: its name, and its value, which runs from {@code start} to {@code end} of the line. */
    record HostVariable(String name, String value, int start, int end) {}

    /**
     * The variables {@code line}, stripped as Ansible strips it, sets when it is an inventory's host line, as
     * {@code web1 ansible_port=2222 ansible_password="a b c"} is, in order; null when it is no such line, or is a
     * {@code NAME=value} line, as {@code export PASSWORD="a b"} is.
     */
    static @Nullable List<HostVariable> hostVariables(String line) {
        var host = HOST_LINE.matcher(line);
        if (!host.matches() || ASSIGNMENT.matcher(line).matches()) return null;
        var out = new ArrayList<HostVariable>();
        var v = HOST_VARIABLE.matcher(line).region(host.start(1), host.end(1));
        while (v.find()) {
            int group = 4;
            if (v.start(2) >= 0) group = 2;
            else if (v.start(3) >= 0) group = 3;
            out.add(new HostVariable(v.group(1), v.group(group), v.start(group), v.end(group)));
        }
        return out;
    }

    /** Each of {@code found} by its name, its section's in front where two sections share its key. */
    private static List<Value> named(List<Assignment> found) {
        var sharedBy = new HashMap<String, Set<String>>();
        for (var a : found) sharedBy.computeIfAbsent(name(a.key()), _ -> new HashSet<>()).add(Objects.toString(a.section()));
        var out = new ArrayList<Value>();
        for (var a : found) {
            boolean shared = sharedBy.getOrDefault(name(a.key()), Set.of()).size() > 1;
            var key = a.section() == null ? a.key() : a.section() + "." + a.key();
            // USER or PWD as written is a name the environment holds, which SKILL.md's secrets block skips.
            out.add(new Value(valid(shared && a.section() != null ? name(a.section() + "_" + a.key()) : name(a.key()), ""),
                    key, a.value()));
        }
        return out;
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

    /** What a declaration's description starts with when the converter wrote it, before the value's origin. */
    static final String FROM = "From ";
    /** An origin's key for a value that is a whole file. */
    static final String WHOLE_FILE = "the whole file";

    /**
     * Where a value a file held came from, as a declaration's description gives it after {@link #FROM}: the file's
     * path, then its key, or {@link #WHOLE_FILE}, in brackets.
     */
    static String origin(String path, @Nullable String key) {
        return shown(path) + " (" + (key == null ? WHOLE_FILE : key) + ")";
    }

    /** The key an origin names: null for a whole file. */
    record Origin(@Nullable String key) {}

    /**
     * The origin a declaration's {@code description} gives in the file at {@code path}, or null when it names another
     * file or none. The path is matched as {@link #origin} writes it, so one holding a space or a bracket is still the
     * file's, and one named by a value matches any such file in its folder.
     */
    static @Nullable Origin originIn(String description, String path) {
        var prefix = FROM + shown(path) + " (";
        if (!description.startsWith(prefix) || !description.endsWith(")")) return null;
        var key = description.substring(prefix.length(), description.length() - 1);
        if (key.isEmpty()) return null;
        return new Origin(key.equals(WHOLE_FILE) ? null : key);
    }

    /** The file at {@code path}, holding {@code text}, as one value. */
    private static Value whole(String path, String text) {
        return new Value(wholeFileName(path, text), null, text);
    }

    /**
     * A whole-value file's name: its stem as a name, {@code webhook-signing-secret.txt} giving WEBHOOK_SIGNING_SECRET.
     * A file whose name is itself a value has its {@code value} named as a key found in place beside such a name is:
     * by its shape, as GITHUB_TOKEN, else {@link SkillKeyFinder#UNNAMED}.
     */
    static String wholeFileName(String path, String value) {
        if (!nameHoldsAValue(path)) return valid(name(stem(path)), "");
        var shape = SkillKeyFinder.shapeOf(value);
        return valid(shape != null ? shape : SkillKeyFinder.UNNAMED, "");
    }

    /** {@code text} as a secret name: camel case split, upper case, every other character an underscore. */
    static String name(String text) {
        var split = CAMEL.matcher(text).replaceAll("_").toUpperCase(Locale.ROOT);
        var cleaned = NOT_NAME.matcher(split).replaceAll("_");
        cleaned = TRAILING_UNDERSCORES.matcher(LEADING_UNDERSCORES.matcher(cleaned).replaceAll("")).replaceAll("");
        if (cleaned.length() <= MAX_NAME) return cleaned;
        return TRAILING_UNDERSCORES.matcher(cleaned.substring(0, MAX_NAME)).replaceAll("");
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

    /**
     * The file name without its folders, a backup's suffix and its last extension; a dot file keeps its name, and so
     * does one whose extension is a credential's word, as {@code db.password} does.
     */
    static String stem(String path) {
        var file = original(path);
        int dot = file.lastIndexOf('.');
        if (dot <= 0) return file.replaceFirst("^\\.", "");
        return credentialExtension(file) ? file : file.substring(0, dot);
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
