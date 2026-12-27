package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Regression coverage for the notification trampoline task boundary.
 *
 * <p>On a device with a pinned online PiP task, a default-affinity translucent trampoline was
 * started into the pinned task, leaving both reminder destinations paused behind the launcher.
 * The trampoline therefore needs its own task affinity, a fresh task per notification, an opaque
 * normal theme, and destination launches that stay in that foreground task (no NEW_TASK back into
 * the pinned default-affinity task).</p>
 */
public class FollowReminderTaskBoundaryTest {

    @Test
    public void notificationStartsFreshTaskAndDestinationsStayInIt() {
        int flags = FollowReminderTaskBoundary.NOTIFICATION_FLAGS;
        assertTrue((flags & android.content.Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
        assertTrue((flags & android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0);
        assertTrue((flags & android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0);
        assertTrue((flags & android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0);

        int destination = FollowReminderTaskBoundary.DESTINATION_FLAGS;
        assertFalse((destination & android.content.Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
        assertFalse((destination & android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0);
    }

    @Test
    public void manifestIsolatesTrampolineTaskWithOpaqueTheme() throws Exception {
        Document manifest = parse(resourceFile("src/main/AndroidManifest.xml"));
        Element activity = activity(manifest, ".FollowReminderActivity");
        assertNotNull("FollowReminderActivity must be declared", activity);
        assertEquals("${applicationId}.follow_reminder", activity.getAttribute("android:taskAffinity"));
        assertEquals("@style/Theme.FongMi.Downloads.FollowReminder", activity.getAttribute("android:theme"));
        assertFalse(activity.getAttribute("android:theme").contains("Translucent"));
        assertEquals("false", activity.getAttribute("android:exported"));
        assertEquals("singleTop", activity.getAttribute("android:launchMode"));
    }

    @Test
    public void followReminderThemeIsOpaqueAndMatchesOfflineSurface() throws Exception {
        Document styles = parse(resourceFile("src/main/res/values/offline_styles.xml"));
        Element transientTheme = style(styles, "Theme.FongMi.Downloads.FollowReminder");
        assertNotNull("dedicated trampoline theme must exist", transientTheme);
        assertEquals("Theme.FongMi.Downloads", transientTheme.getAttribute("parent"));
        assertEquals("false", item(transientTheme, "android:windowIsTranslucent"));
        assertEquals("@color/offline_white", item(transientTheme, "android:windowBackground"));

        Element baseTheme = style(styles, "Theme.FongMi.Downloads");
        assertNotNull("offline base theme must exist", baseTheme);
        assertEquals("@color/offline_white", item(baseTheme, "android:windowBackground"));
    }

    private static File resourceFile(String relative) {
        File direct = new File(relative);
        if (direct.isFile()) return direct;
        return new File("download", relative);
    }

    private static Document parse(File file) throws Exception {
        assertTrue("missing resource: " + file.getAbsolutePath(), file.isFile());
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(file);
    }

    private static Element activity(Document document, String name) {
        NodeList activities = document.getElementsByTagName("activity");
        for (int i = 0; i < activities.getLength(); i++) {
            Element element = (Element) activities.item(i);
            if (name.equals(element.getAttribute("android:name"))) return element;
        }
        return null;
    }

    private static Element style(Document document, String name) {
        List<Element> styles = elements(document, "style");
        for (Element element : styles) {
            if (name.equals(element.getAttribute("name"))) return element;
        }
        return null;
    }

    private static String item(Element style, String name) {
        NodeList items = style.getElementsByTagName("item");
        for (int i = 0; i < items.getLength(); i++) {
            Element element = (Element) items.item(i);
            if (name.equals(element.getAttribute("name"))) return element.getTextContent().trim();
        }
        return "";
    }

    private static List<Element> elements(Document document, String tag) {
        NodeList nodes = document.getElementsByTagName(tag);
        List<Element> result = new ArrayList<>(nodes.getLength());
        for (int i = 0; i < nodes.getLength(); i++) result.add((Element) nodes.item(i));
        return result;
    }
}
