package com.unhuman.outlookalerter.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MeetingLauncherTest {

    @AfterEach
    void restoreOpener() {
        MeetingLauncher.setOpenerForTesting(null);
        MeetingLauncher.setResolverForTesting(null);
    }

    @Test
    void convertsZoomJoinLinkWithPassword() {
        assertEquals("zoommtg://cvent.zoom.us/join?action=join&confno=123456789&pwd=abc.1",
                MeetingLauncher.toNativeAppUrl("https://cvent.zoom.us/j/123456789?pwd=abc.1"));
    }

    @Test
    void convertsBareZoomJoinLink() {
        assertEquals("zoommtg://zoom.us/join?action=join&confno=123456789",
                MeetingLauncher.toNativeAppUrl("https://zoom.us/j/123456789"));
    }

    @Test
    void convertsZoomStartLink() {
        assertEquals("zoommtg://zoom.us/start?action=start&confno=42",
                MeetingLauncher.toNativeAppUrl("https://zoom.us/s/42"));
    }

    @Test
    void convertsWebinarLinkAndKeepsAllQueryParamsButDropsFragment() {
        assertEquals("zoommtg://us02web.zoom.us/join?action=join&confno=99&tk=t1&pwd=p2",
                MeetingLauncher.toNativeAppUrl("https://us02web.zoom.us/w/99?tk=t1&pwd=p2#success"));
    }

    @Test
    void convertsZoomGovLink() {
        assertEquals("zoommtg://agency.zoomgov.com/join?action=join&confno=7",
                MeetingLauncher.toNativeAppUrl("https://agency.zoomgov.com/j/7"));
    }

    @Test
    void doesNotConvertNonConvertibleUrls() {
        assertNull(MeetingLauncher.toNativeAppUrl(null));
        assertNull(MeetingLauncher.toNativeAppUrl("https://zoom.us/my/someone"));
        assertNull(MeetingLauncher.toNativeAppUrl("https://teams.microsoft.com/l/meetup-join/abc"));
        assertNull(MeetingLauncher.toNativeAppUrl("https://notzoom.us.example.com/j/123"));
        assertNull(MeetingLauncher.toNativeAppUrl("https://evilzoom.us/j/123"));
    }

    @Test
    void personalLinkIsResolvedViaRedirectAndTrackingParamsDropped() throws Exception {
        List<URI> opened = new ArrayList<>();
        MeetingLauncher.setOpenerForTesting(opened::add);
        MeetingLauncher.setResolverForTesting(url ->
                "https://cvent.zoom.us/j/5551234567?pwd=abc&_x_zm_rtaid=T.1.2&_x_zm_rhtaid=518");

        MeetingLauncher.open("https://cvent.zoom.us/my/someone");

        assertEquals(List.of(new URI("zoommtg://cvent.zoom.us/join?action=join&confno=5551234567&pwd=abc")), opened);
    }

    @Test
    void personalLinkKeepsOriginalPasswordWhenRedirectOmitsIt() throws Exception {
        List<URI> opened = new ArrayList<>();
        MeetingLauncher.setOpenerForTesting(opened::add);
        MeetingLauncher.setResolverForTesting(url -> "/j/42?_x_zm_rtaid=T");

        MeetingLauncher.open("https://zoom.us/my/some.one?pwd=orig");

        assertEquals(List.of(new URI("zoommtg://zoom.us/join?action=join&confno=42&pwd=orig")), opened);
    }

    @Test
    void personalLinkFallsBackToBrowserWhenLookupFailsOrIsNotAMeeting() throws Exception {
        List<URI> opened = new ArrayList<>();
        MeetingLauncher.setOpenerForTesting(opened::add);

        MeetingLauncher.setResolverForTesting(url -> { throw new IOException("timeout"); });
        MeetingLauncher.open("https://zoom.us/my/someone");
        MeetingLauncher.setResolverForTesting(url -> null);
        MeetingLauncher.open("https://zoom.us/my/someone");
        MeetingLauncher.setResolverForTesting(url -> "https://example.com/j/123");
        MeetingLauncher.open("https://zoom.us/my/someone");

        URI original = new URI("https://zoom.us/my/someone");
        assertEquals(List.of(original, original, original), opened);
    }

    @Test
    void nativeSchemeUrisBypassTheBrowserOnMacOnly() throws Exception {
        URI zoom = new URI("zoommtg://cvent.zoom.us/join?action=join&confno=1");
        URI web = new URI("https://cvent.zoom.us/j/1");

        assertEquals(true, MeetingLauncher.usesSystemOpenCommand(zoom, "Mac OS X"));
        assertEquals(false, MeetingLauncher.usesSystemOpenCommand(web, "Mac OS X"));
        assertEquals(false, MeetingLauncher.usesSystemOpenCommand(zoom, "Windows 11"));
        assertEquals(false, MeetingLauncher.usesSystemOpenCommand(zoom, null));
    }

    @Test
    void openUsesNativeUrlForZoom() throws Exception {
        List<URI> opened = new ArrayList<>();
        MeetingLauncher.setOpenerForTesting(opened::add);

        MeetingLauncher.open("https://cvent.zoom.us/j/123?pwd=x");

        assertEquals(List.of(new URI("zoommtg://cvent.zoom.us/join?action=join&confno=123&pwd=x")), opened);
    }

    @Test
    void openFallsBackToBrowserUrlWhenNativeLaunchFails() throws Exception {
        List<URI> opened = new ArrayList<>();
        MeetingLauncher.setOpenerForTesting(uri -> {
            if ("zoommtg".equals(uri.getScheme())) {
                throw new IOException("no handler");
            }
            opened.add(uri);
        });

        MeetingLauncher.open("https://cvent.zoom.us/j/123?pwd=x");

        assertEquals(List.of(new URI("https://cvent.zoom.us/j/123?pwd=x")), opened);
    }

    @Test
    void openUsesOriginalUrlForNonZoomLinks() throws Exception {
        List<URI> opened = new ArrayList<>();
        MeetingLauncher.setOpenerForTesting(opened::add);

        MeetingLauncher.open("https://teams.microsoft.com/l/meetup-join/abc");

        assertEquals(List.of(new URI("https://teams.microsoft.com/l/meetup-join/abc")), opened);
    }

    @Test
    void openPropagatesFailureWhenNothingCanOpenTheUrl() {
        MeetingLauncher.setOpenerForTesting(uri -> {
            throw new IOException("nope");
        });

        assertThrows(IOException.class, () -> MeetingLauncher.open("https://example.com/meeting"));
    }
}
