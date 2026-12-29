package com.hwfee.english;

import android.content.Context;
import android.graphics.Typeface;
import android.net.Uri;
import android.webkit.WebResourceResponse;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class SystemFontsCatalogTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void xmlParsingFiltersNoisyFamiliesAndDeduplicatesWeightAliases() throws Exception {
        String xml = "<familyset>"
                + "<family name=\"sans-serif\"/>"
                + "<family name=\"noto-serif\"/>"
                + "<alias name=\"noto-serif-bold\" to=\"noto-serif\"/>"
                + "<family name=\"NotoColorEmoji\"/>"
                + "<family name=\"NotoSansArabic\"/>"
                + "<family name=\"DroidSansFallback\"/>"
                + "<family name=\"casual\"/>"
                + "</familyset>";
        File xmlFile = temp.newFile("fonts.xml");
        try (FileOutputStream out = new FileOutputStream(xmlFile)) {
            out.write(xml.getBytes(StandardCharsets.UTF_8));
        }

        SystemFontsCatalog.CatalogBuild build = SystemFontsCatalog.buildCatalog(
                Collections.singletonList(xmlFile), Collections.emptyList());

        assertNotNull(SystemFontsCatalog.findExact(build.options, "system"));
        assertNotNull(SystemFontsCatalog.findExact(build.options, "sans-serif"));
        assertNotNull(SystemFontsCatalog.findExact(build.options, "serif"));
        assertNotNull(SystemFontsCatalog.findExact(build.options, "noto-serif"));
        assertNotNull(SystemFontsCatalog.findExact(build.options, "casual"));
        assertEquals("Noto Serif", SystemFontsCatalog.findExact(build.options, "noto-serif").label);
        assertNull(SystemFontsCatalog.findExact(build.options, "noto-serif-bold"));
        assertNull(SystemFontsCatalog.findExact(build.options, "NotoColorEmoji"));
        assertNull(SystemFontsCatalog.findExact(build.options, "NotoSansArabic"));
        assertNull(SystemFontsCatalog.findExact(build.options, "DroidSansFallback"));
    }

    @Test
    public void readsSfntFamilyNameAndExposesOpaqueAllowlistedId() throws Exception {
        File ttf = temp.newFile("MyVendorSans.ttf");
        try (FileOutputStream out = new FileOutputStream(ttf)) {
            out.write(buildMinimalTtf("My Vendor Sans", "厂商黑体"));
        }

        SystemFontsCatalog.SfntNames names = SystemFontsCatalog.readSfntFamilyNames(ttf);
        assertNotNull(names);
        assertEquals("My Vendor Sans", names.family);
        assertEquals("厂商黑体", names.zhLabel);

        SystemFontsCatalog.CatalogBuild build = SystemFontsCatalog.buildCatalog(
                Collections.emptyList(), List.of(ttf));
        SystemFontsCatalog.FontOption added = SystemFontsCatalog.findExact(build.options, "file-my-vendor-sans");
        assertNotNull(added);
        assertEquals("file", added.kind);
        assertEquals("厂商黑体", added.label);
        assertEquals("My Vendor Sans", added.localName);
        assertEquals("/system-font/file-my-vendor-sans", added.url);
        assertFalse(added.toJson().toString().contains(ttf.getAbsolutePath()));
        assertEquals(ttf, build.files.get("file-my-vendor-sans"));
    }

    @Test
    public void persistsSelectionAndFallsBackToSystemForUnknownId() {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences(SystemFontsCatalog.PREFS, Context.MODE_PRIVATE).edit().clear().commit();

        assertEquals("system", SystemFontsCatalog.getSelectedId(context));
        SystemFontsCatalog.setSelected(context, "serif");
        assertEquals("serif", SystemFontsCatalog.getSelected(context).id);

        context.getSharedPreferences(SystemFontsCatalog.PREFS, Context.MODE_PRIVATE)
                .edit().putString(SystemFontsCatalog.KEY_ID, "removed-oem-font").commit();
        assertEquals("system", SystemFontsCatalog.getSelected(context).id);
    }

    @Test
    public void serveSystemFontRejectsUnknownIdsAndTraversal() throws Exception {
        WebResourceResponse missing = LessonServer.serveSystemFont("does-not-exist");
        assertEquals(404, missing.getStatusCode());
        WebResourceResponse traversal = LessonServer.serveSystemFont("../etc/passwd");
        assertEquals(404, traversal.getStatusCode());
        assertFalse(LessonWebViewClient.isAppOrigin(Uri.parse("https://evil.example/system-font/foo")));
        assertTrue(LessonWebViewClient.isAppOrigin(Uri.parse("https://localhost/system-font/foo")));
    }

    @Test
    public void genericSelectedFontSkipsFullCatalogScanOnColdStart() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences(SystemFontsCatalog.PREFS, Context.MODE_PRIVATE)
                .edit().putString(SystemFontsCatalog.KEY_ID, "serif").commit();

        java.lang.reflect.Field cacheField = SystemFontsCatalog.class.getDeclaredField("cachedOptions");
        cacheField.setAccessible(true);
        Object saved = cacheField.get(null);
        cacheField.set(null, null);
        try {
            SystemFontsCatalog.FontOption selected = SystemFontsCatalog.getSelected(context);
            assertEquals("serif", selected.id);
            assertEquals("serif", selected.cssFamily);
            assertEquals("系统衬线", selected.label);
            assertNull("generic preset lookup must not parse XML/TTF files", cacheField.get(null));
        } finally {
            cacheField.set(null, saved);
        }
    }

    @Test
    public void nonPresetSelectedFontUsesPersistedSnapshotWithoutRescanningOnColdStart() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File ttf = temp.newFile("ColdStartVendor.ttf");
        try (FileOutputStream out = new FileOutputStream(ttf)) {
            out.write(buildMinimalTtf("Cold Start Vendor", "冷启厂商"));
        }
        java.lang.reflect.Field cacheField = SystemFontsCatalog.class.getDeclaredField("cachedOptions");
        cacheField.setAccessible(true);
        Object saved = cacheField.get(null);
        java.lang.reflect.Field filesField = SystemFontsCatalog.class.getDeclaredField("cachedFiles");
        filesField.setAccessible(true);
        Object savedFiles = filesField.get(null);
        try {
            SystemFontsCatalog.FontOption custom = new SystemFontsCatalog.FontOption(
                    "file-cold-start-vendor", "冷启厂商", "file", "", "Cold Start Vendor",
                    "/system-font/file-cold-start-vendor", ttf);
            List<SystemFontsCatalog.FontOption> options = List.of(
                    new SystemFontsCatalog.FontOption("system", "跟随系统", "generic", "", "", "", null), custom);
            java.lang.reflect.Method writeMethod = SystemFontsCatalog.class.getDeclaredMethod(
                    "writeSnapshot", Context.class, SystemFontsCatalog.FontOption.class, List.class);
            writeMethod.setAccessible(true);
            writeMethod.invoke(null, context, custom, options);
            context.getSharedPreferences(SystemFontsCatalog.PREFS, Context.MODE_PRIVATE)
                    .edit().putString(SystemFontsCatalog.KEY_ID, custom.id).commit();

            cacheField.set(null, null);
            filesField.set(null, null);
            SystemFontsCatalog.FontOption selected = SystemFontsCatalog.getSelected(context);
            assertEquals(custom.id, selected.id);
            assertEquals("冷启厂商", selected.label);
            assertEquals("file", selected.kind);
            assertNull("non-preset snapshot lookup must not trigger listFonts() scan", cacheField.get(null));

            // Modifying the font file invalidates the file-based snapshot and falls back to catalog lookup.
            assertTrue(ttf.setLastModified(ttf.lastModified() + 5000));
            java.lang.reflect.Method readMethod = SystemFontsCatalog.class.getDeclaredMethod(
                    "readSnapshot", Context.class, String.class);
            readMethod.setAccessible(true);
            assertNull(readMethod.invoke(null, context, custom.id));
            cacheField.set(null, List.of(options.get(0)));
            assertEquals("system", SystemFontsCatalog.getSelected(context).id);
        } finally {
            cacheField.set(null, saved);
            filesField.set(null, savedFiles);
        }
    }

    @Test
    public void snapshotRoundTripPreservesXmlOptionAndTypefaceIdentity() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File missingXml = new File(context.getFilesDir(), "nonexistent-fonts.xml");
        assertFalse(missingXml.exists());
        java.lang.reflect.Field cacheField = SystemFontsCatalog.class.getDeclaredField("cachedOptions");
        cacheField.setAccessible(true);
        Object saved = cacheField.get(null);
        try {
            SystemFontsCatalog.FontOption xmlOption = new SystemFontsCatalog.FontOption(
                    "xml", "Casual", "xml", "casual", "", "", null);
            List<SystemFontsCatalog.FontOption> options = List.of(
                    new SystemFontsCatalog.FontOption("system", "跟随系统", "generic", "", "", "", null), xmlOption);
            java.lang.reflect.Method writeMethod = SystemFontsCatalog.class.getDeclaredMethod(
                    "writeSnapshot", Context.class, SystemFontsCatalog.FontOption.class, List.class);
            writeMethod.setAccessible(true);
            writeMethod.invoke(null, context, xmlOption, options);

            java.lang.reflect.Method readMethod = SystemFontsCatalog.class.getDeclaredMethod(
                    "readSnapshot", Context.class, String.class);
            readMethod.setAccessible(true);
            SystemFontsCatalog.FontOption restored = (SystemFontsCatalog.FontOption)
                    readMethod.invoke(null, context, "xml");
            assertNotNull(restored);
            assertEquals(xmlOption.id, restored.id);
            assertEquals(xmlOption.label, restored.label);
            assertEquals(xmlOption.kind, restored.kind);
            assertEquals(xmlOption.cssFamily, restored.cssFamily);
            assertSame(SystemFontsCatalog.resolveTypeface(xmlOption), SystemFontsCatalog.resolveTypeface(restored));

            // Typeface cache is keyed by id and returns same instance across snapshot/list instances.
            SystemFontsCatalog.resolveTypeface(xmlOption);
            int before = SystemFontsCatalog.typefaceResolveCount();
            for (int i = 0; i < 50; i++) SystemFontsCatalog.resolveTypeface(restored);
            assertEquals(before, SystemFontsCatalog.typefaceResolveCount());
        } finally {
            cacheField.set(null, saved);
        }
    }

    @Test
    public void resolveTypefaceCachesDecodedTypefacePerOption() {
        FontOptionHolder holder = new FontOptionHolder();
        SystemFontsCatalog.FontOption option = holder.option("serif");
        int before = SystemFontsCatalog.typefaceResolveCount();
        Typeface first = SystemFontsCatalog.resolveTypeface(option);
        for (int i = 0; i < 200; i++) {
            assertSame(first, SystemFontsCatalog.resolveTypeface(option));
        }
        assertTrue("expected zero extra Typeface resolutions on cache hits, got "
                + (SystemFontsCatalog.typefaceResolveCount() - before - 1),
                SystemFontsCatalog.typefaceResolveCount() - before <= 1);
    }

    private static final class FontOptionHolder {
        SystemFontsCatalog.FontOption option(String id) {
            return SystemFontsCatalog.findExact(SystemFontsCatalog.buildCatalog(
                    Collections.emptyList(), Collections.emptyList()).options, id);
        }
    }

    private static byte[] buildMinimalTtf(String enFamily, String zhFamily) throws Exception {
        byte[] enBytes = enFamily.getBytes(StandardCharsets.UTF_16BE);
        byte[] zhBytes = zhFamily.getBytes(StandardCharsets.UTF_16BE);
        ByteArrayOutputStream nameTable = new ByteArrayOutputStream();
        DataOutputStream nd = new DataOutputStream(nameTable);
        nd.writeShort(0); // format
        nd.writeShort(2); // count
        nd.writeShort(6 + 2 * 12); // stringOffset
        // Record 0: EN NameID 16
        nd.writeShort(3); // platformID Windows
        nd.writeShort(1); // encodingID Unicode BMP
        nd.writeShort(0x0409); // en-US
        nd.writeShort(16); // typographic family name
        nd.writeShort(enBytes.length);
        nd.writeShort(0);
        // Record 1: zh-CN NameID 16
        nd.writeShort(3);
        nd.writeShort(1);
        nd.writeShort(0x0804); // zh-CN
        nd.writeShort(16);
        nd.writeShort(zhBytes.length);
        nd.writeShort(enBytes.length);
        nd.write(enBytes);
        nd.write(zhBytes);
        byte[] nameBytes = nameTable.toByteArray();

        ByteArrayOutputStream ttf = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(ttf);
        d.writeInt(0x00010000); // TrueType
        d.writeShort(1); // numTables
        d.writeShort(16); // searchRange
        d.writeShort(0); // entrySelector
        d.writeShort(0); // rangeShift
        d.writeInt(0x6E616D65); // 'name'
        d.writeInt(0); // checkSum
        d.writeInt(12 + 16); // offset
        d.writeInt(nameBytes.length);
        d.write(nameBytes);
        return ttf.toByteArray();
    }
}
