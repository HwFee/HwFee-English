package com.hwfee.english;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.graphics.fonts.FontStyle;
import android.graphics.fonts.SystemFonts;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Discovers system-installed Android fonts without bundling any font files in the APK.
 *
 * Extra OEM/user font files discovered via {@link SystemFonts#getAvailableFonts()} are
 * exposed through opaque allowlisted IDs mapped internally to {@link File} objects so
 * raw filesystem paths never cross into WebView JavaScript.
 */
public final class SystemFontsCatalog {
    public static final String PREFS = "hwfee-font";
    private static final String SNAPSHOT_PREFS = "hwfee-font-selection-snapshot";
    public static final String KEY_ID = "id";
    public static final String DEFAULT_ID = "system";

    private static final long MAX_FONT_FILE_BYTES = 24L * 1024 * 1024;
    private static final int MAX_NAME_RECORDS = 512;
    private static final int MAX_SFNT_TABLES = 128;

    private static final String[] SYSTEM_FONT_XMLS = {
            "/system/etc/font_fallback.xml",
            "/system/etc/fonts.xml",
            "/product/etc/fonts_customization.xml",
            "/system_ext/etc/fonts_customization.xml",
    };

    private static final Pattern NOISY_FAMILY = Pattern.compile(
            "(emoji|symbol|clock|math|braille|barcode|noto-?color|arabic|hebrew|thai|devanagari|"
                    + "bengali|tamil|telugu|kannada|malayalam|gujarati|gurmukhi|oriya|sinhala|"
                    + "myanmar|khmer|lao|tibetan|armenian|georgian|ethiopic|naskh|kufi|adlam|"
                    + "cherokee|bopomofo|mongolian|syriac|thaana|coptic|glagolitic|olchiki|"
                    + "saurashtra|syloti|tagalog|tagbanwa|taile|taitham|taiviet|yi\\b|vai\\b|"
                    + "osmanya|phagspa|rejang|samaritan|shavian|sundanese|tiffinagh|ugaritic|"
                    + "balinese|bamum|batak|buginese|buhid|cham|deseret|egyptian|gothic|hanunoo|"
                    + "imperial|inscriptional|javanese|kayah|kharoshthi|lepcha|limbu|linear|"
                    + "lisu|lycian|lydian|mandaic|meetei|newtailue|nko|ogham|olditalic|oldpersian|"
                    + "oldturkic|runic|cuneiform|cypriot|avestan|brahmi|kaithi|phoenician|"
                    + "chakma|elbasan|grantha|khojki|khudawadi|mahajani|manichaean|meroitic|"
                    + "modi|mro|nabataean|oldnorth|oldpermic|oldsouth|pahawh|palmyrene|paucin|"
                    + "psalter|sharada|siddham|sora|tirhuta|warang|bassa|caucasian|duployan|"
                    + "linear-?a|mendekikakui|ahom|anatolian|hatran|multani|oldhungarian|"
                    + "signwriting|adlam|bhaiksuki|marchen|newa|osage|tangut|zanabazar|soyombo|"
                    + "masaram|nushu|dogra|gunjala|hanifirohingya|makasar|medefaidrin|old-?sogdian|"
                    + "sogdian|elymaic|nandinagari|nyiakeng|wancho|chorasmian|dives|khitan|yezidi|"
                    + "cypro|old-?uyghur|tangsa|toto|vithkuqi|kawi|nagmundari|garay|gurung|kirat|"
                    + "olonal|sunuwar|todhri|tulu|lastresort|fallback|android-?clock)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern WEIGHT_SUFFIX = Pattern.compile(
            "-(thin|hairline|extralight|ultralight|light|regular|medium|semibold|demibold|bold|extrabold|ultrabold|black|heavy)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SLUG_CLEAN = Pattern.compile("[^a-z0-9]+");
    private static final Pattern FONT_NAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]+");

    private static volatile List<FontOption> cachedOptions;
    private static volatile Map<String, File> cachedFiles;
    private static final List<FontOption> GENERIC_OPTIONS = createGenericOptions();
    private static final Map<String, Typeface> TYPEFACE_CACHE = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger TYPEFACE_RESOLVE_COUNT =
            new java.util.concurrent.atomic.AtomicInteger();

    private SystemFontsCatalog() {}

    public static final class FontOption {
        public final String id;
        public final String label;
        public final String kind;      // "generic" | "xml" | "file"
        public final String cssFamily; // non-empty for generic/xml (except "system")
        public final String localName; // SFNT family name for "file"
        public final String url;       // "/system-font/<id>" for "file", else ""
        final File file;               // internal only; never serialized to JS

        FontOption(String id, String label, String kind, String cssFamily,
                   String localName, String url, File file) {
            this.id = id;
            this.label = label;
            this.kind = kind;
            this.cssFamily = cssFamily == null ? "" : cssFamily;
            this.localName = localName == null ? "" : localName;
            this.url = url == null ? "" : url;
            this.file = file;
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("id", id);
                obj.put("label", label);
                obj.put("kind", kind);
                obj.put("cssFamily", cssFamily);
                obj.put("localName", localName);
                obj.put("url", url);
            } catch (Exception ignored) {
                // Static string fields cannot fail JSON serialization.
            }
            return obj;
        }
    }

    public static synchronized List<FontOption> listFonts() {
        if (cachedOptions != null) return cachedOptions;
        List<File> xmls = new ArrayList<>();
        for (String path : SYSTEM_FONT_XMLS) {
            File f = new File(path);
            if (f.isFile() && f.canRead()) xmls.add(f);
        }
        List<File> extraFiles = collectAvailableFontFiles();
        CatalogBuild built = buildCatalog(xmls, extraFiles);
        cachedOptions = built.options;
        cachedFiles = built.files;
        return cachedOptions;
    }

    public static File resolveFontFile(String id) {
        if (id == null || id.isEmpty()) return null;
        if (cachedFiles == null) listFonts();
        Map<String, File> map = cachedFiles;
        return map == null ? null : map.get(id);
    }

    static int typefaceResolveCount() {
        return TYPEFACE_RESOLVE_COUNT.get();
    }

    public static JSONArray listFontsJson() {
        JSONArray arr = new JSONArray();
        for (FontOption opt : listFonts()) {
            arr.put(opt.toJson());
        }
        return arr;
    }

    public static String getSelectedId(Context context) {
        String id = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ID, DEFAULT_ID);
        return (id == null || id.isEmpty()) ? DEFAULT_ID : id;
    }

    public static FontOption getSelected(Context context) {
        String selectedId = getSelectedId(context);
        FontOption generic = findExact(GENERIC_OPTIONS, selectedId);
        if (generic != null) return generic;
        List<FontOption> inMemory = cachedOptions;
        if (inMemory != null) return findById(inMemory, selectedId);
        FontOption snapshot = readSnapshot(context, selectedId);
        if (snapshot != null) return snapshot;
        List<FontOption> options = listFonts();
        FontOption exact = findExact(options, selectedId);
        if (exact != null && !"generic".equals(exact.kind)) writeSnapshot(context, exact, options);
        return findById(options, selectedId);
    }

    public static FontOption setSelected(Context context, String id) {
        if (id == null || id.isEmpty()) throw new IllegalArgumentException("Missing font id");
        List<FontOption> options = listFonts();
        FontOption match = findExact(options, id);
        if (match == null) throw new IllegalArgumentException("Unknown font id: " + id);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ID, match.id)
                .apply();
        if (!"generic".equals(match.kind)) writeSnapshot(context, match, options);
        resolveTypeface(match);
        return match;
    }

    public static Typeface resolveTypeface(FontOption option) {
        if (option == null || DEFAULT_ID.equals(option.id)) return Typeface.DEFAULT;
        Typeface cached = TYPEFACE_CACHE.get(option.id);
        if (cached != null) return cached;
        Typeface resolved = resolveTypefaceUncached(option);
        Typeface previous = TYPEFACE_CACHE.putIfAbsent(option.id, resolved);
        return previous != null ? previous : resolved;
    }

    private static String xmlSignature() {
        StringBuilder sig = new StringBuilder();
        for (String path : SYSTEM_FONT_XMLS) {
            File f = new File(path);
            if (f.isFile() && f.canRead()) {
                sig.append(path).append('|').append(f.length()).append('|').append(f.lastModified()).append(';');
            }
        }
        return sig.toString();
    }

    private static String parentDirsSignature(List<FontOption> options) {
        Set<String> dirs = new java.util.TreeSet<>();
        for (FontOption option : options) {
            if (option.file == null) continue;
            String parent = option.file.getParent();
            if (parent != null) dirs.add(parent);
        }
        StringBuilder sig = new StringBuilder();
        for (String dir : dirs) {
            File f = new File(dir);
            sig.append(dir).append('|').append(f.lastModified()).append(';');
        }
        return sig.toString();
    }

    private static FontOption readSnapshot(Context context, String selectedId) {
        try {
            String raw = context.getSharedPreferences(SNAPSHOT_PREFS, Context.MODE_PRIVATE).getString("entry", null);
            if (raw == null) return null;
            JSONObject obj = new JSONObject(raw);
            if (!selectedId.equals(obj.optString("id")) || !xmlSignature().equals(obj.optString("xmlSig"))) return null;
            String kind = obj.optString("kind");
            File file = obj.optString("file").isEmpty() ? null : new File(obj.optString("file"));
            if ("file".equals(kind)) {
                if (file == null || !file.isFile() || file.length() != obj.optLong("fileLen", -1)
                        || file.lastModified() != obj.optLong("fileMtime", -1)) return null;
                String currentDirs = obj.optString("dirsSig");
                if (currentDirs.isEmpty()) return null;
                for (String entry : currentDirs.split(";")) {
                    if (entry.isEmpty()) continue;
                    int bar = entry.lastIndexOf('|');
                    if (bar <= 0) return null;
                    File dir = new File(entry.substring(0, bar));
                    long expected = Long.parseLong(entry.substring(bar + 1));
                    if (dir.lastModified() != expected) return null;
                }
            } else if (!"xml".equals(kind)) {
                return null;
            }
            return new FontOption(obj.optString("id"), obj.optString("label"), kind,
                    obj.optString("cssFamily"), obj.optString("localName"), obj.optString("url"), file);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void writeSnapshot(Context context, FontOption option, List<FontOption> options) {
        try {
            JSONObject obj = option.toJson();
            obj.put("xmlSig", xmlSignature());
            obj.put("file", option.file == null ? "" : option.file.getAbsolutePath());
            obj.put("fileLen", option.file == null ? 0 : option.file.length());
            obj.put("fileMtime", option.file == null ? 0 : option.file.lastModified());
            obj.put("dirsSig", parentDirsSignature(options));
            context.getSharedPreferences(SNAPSHOT_PREFS, Context.MODE_PRIVATE)
                    .edit().putString("entry", obj.toString()).apply();
        } catch (Exception ignored) {
            // Snapshot caching is best-effort; catalog scan remains the source of truth.
        }
    }

    private static Typeface resolveTypefaceUncached(FontOption option) {
        TYPEFACE_RESOLVE_COUNT.incrementAndGet();
        if ("file".equals(option.kind) && option.file != null) {
            try {
                if (option.file.isFile()) return Typeface.createFromFile(option.file);
            } catch (Exception ignored) {
                return Typeface.DEFAULT;
            }
        }
        if (!option.cssFamily.isEmpty()) {
            String primary = option.cssFamily.split(",")[0].trim();
            if (!primary.isEmpty()) return Typeface.create(primary, Typeface.NORMAL);
        }
        return Typeface.DEFAULT;
    }

    private static List<FontOption> createGenericOptions() {
        List<FontOption> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        addGeneric(list, seen, "system", "跟随系统", "");
        addGeneric(list, seen, "sans-serif", "系统无衬线", "sans-serif");
        addGeneric(list, seen, "serif", "系统衬线", "serif");
        addGeneric(list, seen, "sans-serif-condensed", "系统窄体", "sans-serif-condensed, sans-serif");
        addGeneric(list, seen, "monospace", "系统等宽", "monospace");
        return Collections.unmodifiableList(list);
    }

    // Package-private helpers for deterministic unit testing.

    static final class CatalogBuild {
        final List<FontOption> options;
        final Map<String, File> files;

        CatalogBuild(List<FontOption> options, Map<String, File> files) {
            this.options = Collections.unmodifiableList(options);
            this.files = Collections.unmodifiableMap(files);
        }
    }

    static FontOption findById(List<FontOption> options, String id) {
        FontOption match = findExact(options, id);
        return match != null ? match : options.get(0);
    }

    static FontOption findExact(List<FontOption> options, String id) {
        if (id == null) return null;
        for (FontOption opt : options) {
            if (opt.id.equals(id)) return opt;
        }
        return null;
    }

    static CatalogBuild buildCatalog(List<File> xmlFiles, List<File> fontFiles) {
        List<FontOption> options = new ArrayList<>();
        Map<String, File> fileMap = new LinkedHashMap<>();
        Set<String> seenNames = new HashSet<>();

        // 1. Always include Android generic presets first.
        options.addAll(GENERIC_OPTIONS);
        for (FontOption generic : GENERIC_OPTIONS) {
            seenNames.add(generic.id.toLowerCase(Locale.ROOT));
        }

        // 2. Parse system font config XMLs for named families and aliases.
        List<String> xmlNames = new ArrayList<>();
        for (File xml : xmlFiles) {
            if (xml == null || !xml.isFile() || !xml.canRead()) continue;
            try (InputStream in = new FileInputStream(xml)) {
                xmlNames.addAll(parseFontXmlNames(in));
            } catch (Exception ignored) {
                // Skip unreadable vendor XMLs cleanly.
            }
        }
        Set<String> rawXmlLower = new HashSet<>();
        for (String name : xmlNames) rawXmlLower.add(name.toLowerCase(Locale.ROOT));

        for (String name : xmlNames) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (seenNames.contains(lower)) continue;
            if (isNoisyFamily(lower)) continue;
            // Drop redundant weight aliases (e.g. sans-serif-medium) when the base family exists.
            String stripped = WEIGHT_SUFFIX.matcher(lower).replaceFirst("");
            if (!stripped.equals(lower) && (seenNames.contains(stripped) || rawXmlLower.contains(stripped))) {
                continue;
            }
            seenNames.add(lower);
            options.add(new FontOption(name, humanizeName(name), "xml", name, "", "", null));
        }

        // 3. Add unique readable TTF/OTF system font files not already covered above.
        Set<String> seenFileIds = new HashSet<>();
        for (File file : fontFiles) {
            if (!isCandidateFontFile(file)) continue;

            SfntNames names = readSfntFamilyNames(file);
            if (names == null || names.family == null || names.family.isEmpty()) continue;
            String familyLower = names.family.toLowerCase(Locale.ROOT);
            String familySlug = normalizeSlug(familyLower);
            if (isNoisyFamily(familyLower) || seenNames.contains(familyLower) || seenNames.contains(familySlug)) {
                continue;
            }
            seenNames.add(familyLower);
            seenNames.add(familySlug);

            String baseId = "file-" + (familySlug.isEmpty() ? "font" : familySlug);
            String id = baseId;
            int suffix = 2;
            while (seenFileIds.contains(id)) {
                id = baseId + "-" + suffix++;
            }
            seenFileIds.add(id);

            String label = (names.zhLabel != null && !names.zhLabel.isEmpty())
                    ? names.zhLabel : names.family;
            fileMap.put(id, file);
            options.add(new FontOption(id, label, "file", "", names.family, "/system-font/" + id, file));
        }

        return new CatalogBuild(options, fileMap);
    }

    private static void addGeneric(List<FontOption> out, Set<String> seen,
                                   String id, String label, String cssFamily) {
        seen.add(id.toLowerCase(Locale.ROOT));
        out.add(new FontOption(id, label, "generic", cssFamily, "", "", null));
    }

    static List<String> parseFontXmlNames(InputStream in) throws Exception {
        List<String> names = new ArrayList<>();
        XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
        factory.setNamespaceAware(false);
        XmlPullParser parser = factory.newPullParser();
        parser.setInput(in, "UTF-8");
        int event = parser.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String tag = parser.getName();
                if ("family".equals(tag) || "alias".equals(tag)) {
                    String name = parser.getAttributeValue(null, "name");
                    if (name != null) {
                        String trimmed = name.trim();
                        if (!trimmed.isEmpty() && FONT_NAME_PATTERN.matcher(trimmed).matches()) {
                            names.add(trimmed);
                        }
                    }
                }
            }
            event = parser.next();
        }
        return names;
    }

    private static List<File> collectAvailableFontFiles() {
        try {
            Set<Font> fonts = SystemFonts.getAvailableFonts();
            if (fonts == null || fonts.isEmpty()) return Collections.emptyList();
            Map<String, Font> bestPerKey = new LinkedHashMap<>();
            Map<String, File> filePerKey = new LinkedHashMap<>();
            for (Font font : fonts) {
                if (font == null) continue;
                File file = font.getFile();
                if (!isCandidateFontFile(file)) continue;
                String nameLower = file.getName().toLowerCase(Locale.ROOT);

                // Group by directory + base filename stem before weight suffix so we pick upright regular.
                String stem = WEIGHT_SUFFIX.matcher(nameLower.substring(0, nameLower.length() - 4)).replaceFirst("");
                String groupKey = file.getParent() + "/" + stem;
                Font prev = bestPerKey.get(groupKey);
                if (prev == null || scoreFont(font) < scoreFont(prev)) {
                    bestPerKey.put(groupKey, font);
                    filePerKey.put(groupKey, file);
                }
            }
            return new ArrayList<>(filePerKey.values());
        } catch (Throwable ignored) {
            // Robolectric or restricted environments may not expose SystemFonts.
            return Collections.emptyList();
        }
    }

    private static int scoreFont(Font font) {
        FontStyle style = font.getStyle();
        int slantPenalty = (style.getSlant() == FontStyle.FONT_SLANT_UPRIGHT) ? 0 : 10000;
        int weightDist = Math.abs(style.getWeight() - FontStyle.FONT_WEIGHT_NORMAL);
        return slantPenalty + weightDist;
    }

    private static boolean isCandidateFontFile(File file) {
        if (file == null || !file.isFile() || !file.canRead()) return false;
        long len = file.length();
        if (len <= 0 || len > MAX_FONT_FILE_BYTES) return false;
        String lower = file.getName().toLowerCase(Locale.ROOT);
        return (lower.endsWith(".ttf") || lower.endsWith(".otf")) && !isNoisyFamily(lower);
    }

    static boolean isNoisyFamily(String lower) {
        return lower == null || lower.isEmpty() || NOISY_FAMILY.matcher(lower).find();
    }

    static String humanizeName(String raw) {
        String[] parts = raw.replace('_', '-').split("-");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) sb.append(part.substring(1));
        }
        return sb.length() > 0 ? sb.toString() : raw;
    }

    private static String normalizeSlug(String lower) {
        return SLUG_CLEAN.matcher(lower).replaceAll("-").replaceAll("^-+|-+$", "");
    }

    static final class SfntNames {
        final String family;
        final String zhLabel;

        SfntNames(String family, String zhLabel) {
            this.family = family;
            this.zhLabel = zhLabel;
        }
    }

    /** Compact pure-Java reader for the SFNT 'name' table (NameID 16 preferred over NameID 1). */
    static SfntNames readSfntFamilyNames(File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long fileLen = raf.length();
            if (fileLen < 12) return null;
            int sfntVersion = raf.readInt();
            // Accept TrueType (0x00010000, 'true') and OpenType CFF ('OTTO').
            if (sfntVersion != 0x00010000 && sfntVersion != 0x4F54544F && sfntVersion != 0x74727565) {
                return null;
            }
            int numTables = raf.readUnsignedShort();
            if (numTables <= 0 || numTables > MAX_SFNT_TABLES) return null;
            raf.skipBytes(6); // searchRange, entrySelector, rangeShift

            long nameOffset = -1;
            long nameLength = -1;
            for (int i = 0; i < numTables; i++) {
                if (raf.getFilePointer() + 16 > fileLen) return null;
                int tag = raf.readInt();
                raf.skipBytes(4); // checkSum
                long offset = raf.readInt() & 0xFFFFFFFFL;
                long length = raf.readInt() & 0xFFFFFFFFL;
                if (tag == 0x6E616D65) { // 'name'
                    nameOffset = offset;
                    nameLength = length;
                    break;
                }
            }
            if (nameOffset < 0 || nameLength < 6 || nameOffset + nameLength > fileLen) return null;

            raf.seek(nameOffset);
            raf.skipBytes(2); // format
            int count = raf.readUnsignedShort();
            int stringOffset = raf.readUnsignedShort();
            if (count <= 0 || count > MAX_NAME_RECORDS) return null;
            long storageStart = nameOffset + stringOffset;
            if (storageStart > fileLen) return null;

            String en16 = null, en1 = null, zh16 = null, zh1 = null;
            for (int i = 0; i < count; i++) {
                long recPos = nameOffset + 6 + (long) i * 12;
                if (recPos + 12 > fileLen) break;
                raf.seek(recPos);
                int platformId = raf.readUnsignedShort();
                int encodingId = raf.readUnsignedShort();
                int languageId = raf.readUnsignedShort();
                int nameId = raf.readUnsignedShort();
                int length = raf.readUnsignedShort();
                int offset = raf.readUnsignedShort();
                if (nameId != 1 && nameId != 16) continue;
                if (length <= 0 || length > 512) continue;
                long strPos = storageStart + offset;
                if (strPos + length > fileLen) continue;

                Charset charset = (platformId == 3 || platformId == 0) ? StandardCharsets.UTF_16BE
                        : (platformId == 1 && encodingId == 0) ? StandardCharsets.ISO_8859_1 : null;
                if (charset == null) continue;
                byte[] bytes = new byte[length];
                raf.seek(strPos);
                raf.readFully(bytes);
                String value = new String(bytes, charset).trim();
                if (value.isEmpty()) continue;

                boolean isZh = platformId == 3 && (languageId == 0x0804 || languageId == 0x0404);
                boolean isEn = (platformId == 3 && languageId == 0x0409)
                        || (platformId == 0)
                        || (platformId == 1 && languageId == 0);
                if (isZh) {
                    if (nameId == 16 && zh16 == null) zh16 = value;
                    else if (nameId == 1 && zh1 == null) zh1 = value;
                } else if (isEn) {
                    if (nameId == 16 && en16 == null) en16 = value;
                    else if (nameId == 1 && en1 == null) en1 = value;
                } else if (nameId == 1 && en1 == null) {
                    en1 = value;
                }
            }
            String family = en16 != null ? en16 : (en1 != null ? en1 : (zh16 != null ? zh16 : zh1));
            String zhLabel = zh16 != null ? zh16 : zh1;
            return family == null ? null : new SfntNames(family, zhLabel);
        } catch (IOException ignored) {
            return null;
        }
    }
}
