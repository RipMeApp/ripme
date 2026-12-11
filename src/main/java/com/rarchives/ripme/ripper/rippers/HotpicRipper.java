package com.rarchives.ripme.ripper.rippers;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import com.rarchives.ripme.ripper.AbstractHTMLRipper;
import com.rarchives.ripme.utils.Http;
import com.rarchives.ripme.utils.Utils;

/**
 * Ripper for HotPic (hotpic.cc, hotpic3.cc, ...).
 *
 * Supported URLs:
 *   https://hotpic3.cc/album/ALBUMID   - one album, original files
 *   https://hotpic3.cc/u/USERNAME      - every album of a user, one subfolder per album
 *   https://hotpic3.cc/t/TAG           - every album with a tag, one subfolder per album
 *
 * Album pages embed a JSON download manifest (script#hp-dl-manifest) that lists the
 * original full-size files (not the /thumb/ webp previews). The CDN requires a Referer.
 */
public class HotpicRipper extends AbstractHTMLRipper {

    private static final Logger logger = LogManager.getLogger(HotpicRipper.class);

    private static final Pattern URL_PATTERN = Pattern.compile(
            "^https?://(?:www\\.)?(hotpic\\d*\\.[a-z]+)/(album|u|t)/([^/?#]+)(?:/(\\d+))?/?(?:[?#].*)?$");

    /** File URL -> subdirectory (album folder) when ripping a user or tag. */
    private final Map<String, String> subdirs = new HashMap<>();

    public HotpicRipper(URL url) throws IOException {
        super(url);
    }

    @Override
    public String getHost() {
        return "hotpic";
    }

    @Override
    public String getDomain() {
        return "hotpic3.cc";
    }

    @Override
    public boolean canRip(URL url) {
        return URL_PATTERN.matcher(url.toExternalForm()).matches();
    }

    @Override
    public URL sanitizeURL(URL url) throws MalformedURLException, URISyntaxException {
        Matcher m = URL_PATTERN.matcher(url.toExternalForm());
        if (!m.matches()) {
            return url;
        }
        // Always start from page 1 of a user/tag listing.
        return new URI("https://" + m.group(1) + "/" + m.group(2) + "/" + m.group(3)).toURL();
    }

    private String kind(URL url) {
        Matcher m = URL_PATTERN.matcher(url.toExternalForm());
        return m.matches() ? m.group(2) : "";
    }

    @Override
    public String getGID(URL url) throws MalformedURLException {
        Matcher m = URL_PATTERN.matcher(url.toExternalForm());
        if (m.matches()) {
            String kind = m.group(2);
            String id = m.group(3);
            return kind.equals("album") ? id : (kind.equals("u") ? "user_" : "tag_") + id;
        }
        throw new MalformedURLException(
                "Expected hotpic URL like https://hotpic3.cc/album/ID, /u/USER or /t/TAG; got " + url);
    }

    @Override
    public String getAlbumTitle(URL url) throws MalformedURLException, URISyntaxException {
        if (kind(url).equals("album")) {
            try {
                JSONObject manifest = getManifest(getCachedFirstPage());
                if (manifest != null) {
                    String title = manifest.getJSONObject("album").optString("title", "").trim();
                    if (!title.isEmpty()) {
                        return safeName(getHost() + "_" + getGID(url) + "_" + title);
                    }
                }
            } catch (IOException e) {
                logger.warn("Could not read album title: " + e.getMessage());
            }
        }
        return super.getAlbumTitle(url);
    }

    /**
     * Folder-safe name that already fits RipMe's 99-char limit. Utils.filesystemSafe truncates
     * after trimming, which can leave a trailing space or dot; Windows rejects such paths.
     */
    public static String safeName(String name) {
        String safe = Utils.filesystemSafe(name);
        if (safe.length() > 99) {
            safe = safe.substring(0, 99);
        }
        return safe.replaceAll("[ .]+$", "");
    }

    private static JSONObject getManifest(Document page) {
        Element script = page.selectFirst("script#hp-dl-manifest");
        if (script == null) {
            return null;
        }
        return new JSONObject(script.data());
    }

    /** Original-quality file URLs of one album page, in album order. */
    private static List<String> getAlbumFiles(Document page) {
        List<String> files = new ArrayList<>();
        JSONObject manifest = getManifest(page);
        if (manifest != null) {
            JSONArray items = manifest.getJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                String href = items.getJSONObject(i).optString("href", "");
                if (!href.isEmpty()) {
                    files.add(href);
                }
            }
            return files;
        }
        // Fallback: originals referenced directly in the page, excluding thumbnails.
        for (Element el : page.select("[data-mod-img]")) {
            Element media = el.selectFirst("img[src], video[src], source[src]");
            if (media != null && !media.attr("src").contains("/thumb/")) {
                files.add(media.absUrl("src"));
            }
        }
        return files;
    }

    /** Album links in the paginated grid of a user or tag page (not the "best/popular" rows). */
    private static List<String> getListingAlbums(Document page) {
        Set<String> albums = new LinkedHashSet<>();
        Elements grids = page.select("div.fd-grid");
        Element grid = grids.isEmpty() ? page.body() : grids.last();
        for (Element a : grid.select("a.fd-card__media[href*=/album/]")) {
            albums.add(a.absUrl("href"));
        }
        return new ArrayList<>(albums);
    }

    @Override
    public List<String> getURLsFromPage(Document page) throws URISyntaxException {
        if (kind(this.url).equals("album")) {
            return getAlbumFiles(page);
        }

        List<String> result = new ArrayList<>();
        for (String albumUrl : getListingAlbums(page)) {
            if (isStopped()) {
                break;
            }
            try {
                sleep(500);
                Document albumPage = fetchWithRetry(albumUrl, page.location());
                String albumId = albumUrl.replaceAll(".*/album/([^/?#]+).*", "$1");
                String title = albumId;
                JSONObject manifest = getManifest(albumPage);
                if (manifest != null) {
                    String t = manifest.getJSONObject("album").optString("title", "").trim();
                    if (!t.isEmpty()) {
                        title = albumId + "_" + t;
                    }
                }
                String subdir = safeName(title);
                for (String file : getAlbumFiles(albumPage)) {
                    subdirs.put(file, subdir);
                    result.add(file);
                }
                if (isThisATest() && !result.isEmpty()) {
                    break;
                }
            } catch (IOException e) {
                logger.warn("Failed to load album " + albumUrl + ": " + e.getMessage());
            }
        }
        return result;
    }

    /**
     * Http retries failed requests, but not a connection the server closes while the body is
     * being read ("closed"), which happens now and then on long listing rips.
     */
    private Document fetchWithRetry(String url, String referrer) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return Http.url(url).referrer(referrer).get();
            } catch (IOException e) {
                last = e;
                logger.warn("Attempt " + attempt + " to load " + url + " failed: " + e.getMessage());
                sleep(2000 * attempt);
            }
        }
        throw last;
    }

    @Override
    public Document getNextPage(Document page) throws IOException, URISyntaxException {
        if (kind(this.url).equals("album")) {
            return null;
        }
        for (Element a : page.select(".hp-pagination-row a.page-link")) {
            if (a.text().toLowerCase().contains("next")) {
                String next = a.absUrl("href");
                if (!next.isEmpty() && !next.endsWith("#")) {
                    sleep(1000);
                    return fetchWithRetry(next, page.location());
                }
            }
        }
        return null;
    }

    @Override
    protected void downloadURL(URL url, int index) {
        Map<String, String> options = new HashMap<>();
        options.put("referrer", "https://" + this.url.getHost() + "/");
        String subdir = subdirs.get(url.toExternalForm());
        if (subdir != null) {
            options.put("subdirectory", subdir);
        } else {
            options.put("prefix", getPrefix(index));
        }
        addURLToDownload(url, options, null);
    }
}
