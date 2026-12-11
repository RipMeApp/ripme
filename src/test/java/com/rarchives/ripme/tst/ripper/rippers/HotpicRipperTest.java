package com.rarchives.ripme.tst.ripper.rippers;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.rarchives.ripme.ripper.rippers.HotpicRipper;

public class HotpicRipperTest extends RippersTest {

    @Test
    public void testGetGID() throws IOException, URISyntaxException {
        URL album = new URI("https://hotpic3.cc/album/A9rPuhN0nDtPw").toURL();
        HotpicRipper ripper = new HotpicRipper(album);
        Assertions.assertEquals("A9rPuhN0nDtPw", ripper.getGID(album));
        Assertions.assertEquals("user_someone", ripper.getGID(new URI("https://hotpic.cc/u/someone").toURL()));
        Assertions.assertEquals("tag_Indian", ripper.getGID(new URI("https://hotpic3.cc/t/Indian/3").toURL()));
    }

    @Test
    public void testCanRip() throws IOException, URISyntaxException {
        HotpicRipper ripper = new HotpicRipper(new URI("https://hotpic3.cc/album/A9rPuhN0nDtPw").toURL());
        Assertions.assertTrue(ripper.canRip(new URI("https://hotpic.cc/album/abc").toURL()));
        Assertions.assertTrue(ripper.canRip(new URI("https://hotpic3.cc/t/Indian/2").toURL()));
        Assertions.assertFalse(ripper.canRip(new URI("https://hotpic3.cc/faq/").toURL()));
    }

    @Test
    public void testSafeNameNoTrailingSpace() throws IOException, URISyntaxException {
        // Title whose 99th character is a space: the folder name must not end in a space or dot.
        String title = "x".repeat(98) + " tail #tag.";
        String name = HotpicRipper.safeName(title);
        Assertions.assertTrue(name.length() <= 99);
        Assertions.assertFalse(name.endsWith(" ") || name.endsWith("."));
        Assertions.assertEquals("x".repeat(98), name);
    }

    @Test
    @Tag("flaky")
    public void testAlbumRip() throws IOException, URISyntaxException {
        testRipper(new HotpicRipper(new URI("https://hotpic3.cc/album/A9rPuhN0nDtPw").toURL()));
    }
}
