package com.rarchives.ripme.tst.ripper.rippers;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;

import com.rarchives.ripme.ripper.rippers.FlickrRipper;

import org.json.JSONObject;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

public class FlickrRipperTest extends RippersTest {
    @Test
    @Tag("slow")
    public void testFlickrAlbum() throws IOException, URISyntaxException {
        FlickrRipper ripper = new FlickrRipper(
                new URI("https://www.flickr.com/photos/leavingallbehind/sets/72157621895942720/").toURL());
        testRipper(ripper);
    }

    @Test
    public void testParseLargestImageURLEmptySizes() throws IOException, URISyntaxException {
        JSONObject emptySizesResponse = new JSONObject("{\"sizes\":{\"size\":[]}}");
        Assertions.assertNull(FlickrRipper.parseLargestImageURL(emptySizesResponse));
    }

    @Test
    public void testParseLargestImageURLSelectsLargest() throws IOException, URISyntaxException {
        JSONObject sizesResponse = new JSONObject(
                "{\"sizes\":{\"size\":["
                        + "{\"width\":100,\"height\":100,\"source\":\"https://example.com/small.jpg\"},"
                        + "{\"width\":1024,\"height\":768,\"source\":\"https://example.com/large.jpg\"},"
                        + "{\"width\":500,\"height\":500,\"source\":\"https://example.com/medium.jpg\"}"
                        + "]}}");
        URL result = FlickrRipper.parseLargestImageURL(sizesResponse);
        Assertions.assertEquals("https://example.com/large.jpg", result.toString());
    }

}
