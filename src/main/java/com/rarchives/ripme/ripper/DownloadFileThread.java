package com.rarchives.ripme.ripper;

import java.io.*;
import java.net.*;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jsoup.HttpStatusException;

import com.rarchives.ripme.ui.RipStatusMessage.STATUS;
import com.rarchives.ripme.utils.Utils;

/**
 * Thread for downloading files. Includes retry logic, observer notifications,
 * and other goodies.
 */
class DownloadFileThread implements Runnable {
    private static final Logger logger = LogManager.getLogger(DownloadFileThread.class);
    private final TokenedUrlGetter tokenedUrlGetter; // Some URLs may be valid for a limited time. This should get a fresh url
    private final RipUrlId ripUrlId;

    private String referrer = "";
    private Map<String, String> cookies = new HashMap<>();

    private final Path directory;
    private String filename;
    private final AbstractRipper observer;
    private final int retries;
    private final Boolean getFileExtFromMIME;

    private final int TIMEOUT;

    private final int retrySleep;
    private final int retryBackoffMultiplier;

    public DownloadFileThread(TokenedUrlGetter tug, RipUrlId ripUrlId, Path directory, String filename, AbstractRipper observer, Boolean getFileExtFromMIME) {
        super();
        this.tokenedUrlGetter = tug;
        this.ripUrlId = ripUrlId;
        this.directory = directory;
        this.filename = filename;
        this.observer = observer;
        this.retries = Utils.getConfigInteger("download.retries", 3);
        this.TIMEOUT = Utils.getConfigInteger("download.timeout", 60000);
        this.retrySleep = Utils.getConfigInteger("download.retry.sleep", 1000);
        this.retryBackoffMultiplier = Utils.getConfigInteger("download.retry.backoff.multiplier", 2);
        this.getFileExtFromMIME = getFileExtFromMIME;
    }

    public void setReferrer(String referrer) {
        this.referrer = referrer;
    }


    public void setCookies(Map<String, String> cookies) {
        this.cookies = cookies;
    }

    /**
     * Attempts to download the file. Retries as needed. Notifies observers upon
     * completion/error/warn.
     */
    @Override
    public void run() {

        if (observer.isStopped()) {
            // TODO add handler for graceful stop
            observer.downloadErrored(ripUrlId, Utils.getLocalizedString("download.interrupted"));
            return;
        }

        URL url = null;
        try {
            url = tokenedUrlGetter.getTokenedUrl();
        } catch (HttpStatusException e) {
            observer.downloadErrored(ripUrlId, "Failed to get URL for " + ripUrlId);
            logger.error("[!] Failed to get URL for " + ripUrlId);
            return; // do not retry
        } catch (IOException | URISyntaxException e) {
            logger.error("[!] Failed to get URL for " + ripUrlId, e);
            observer.downloadErrored(ripUrlId, "Failed to get URL for " + ripUrlId);
            return; // do not retry
        }
        if (filename == null) {
            // Strip token query parameters
            filename = Path.of(url.getPath()).getFileName().toString();
        }
        // First thing we make sure the file name doesn't have any illegal chars in it
        filename = Utils.sanitizeSaveAs(filename);
        if (AbstractRipper.shouldIgnoreExtension(url)) {
            observer.sendUpdate(STATUS.DOWNLOAD_SKIP, "Skipping " + url.toExternalForm() + " - ignored extension");
            return;
        }

        if (!Files.exists(directory)) {
            logger.info("[+] Creating directory: " + directory);
            try {
                Files.createDirectories(directory);
            } catch (IOException e) {
                logger.error("Error creating directory", e);
                observer.downloadErrored(ripUrlId, "Error creating directory: " + directory + " ; " +  e.getMessage());
                return;
            }
        }

        File saveAs = directory.resolve(filename).toFile();
        String prettySaveAs = Utils.removeCWD(saveAs.toPath());

        long fileSize = 0;
        int bytesTotal;
        int bytesDownloaded = 0;
        if (saveAs.exists() && observer.tryResumeDownload()) {
            fileSize = saveAs.length();
        }

        if (saveAs.exists() && !observer.tryResumeDownload() && !getFileExtFromMIME
                || Utils.fuzzyExists(Paths.get(saveAs.getParent()), saveAs.getName()) && getFileExtFromMIME
                        && !observer.tryResumeDownload()) {
            if (Utils.getConfigBoolean("file.overwrite", false)) {
                logger.info("[!] " + Utils.getLocalizedString("deleting.existing.file") + prettySaveAs);
                if (!saveAs.delete()) logger.error("could not delete existing file: " + saveAs.getAbsolutePath());
            } else {
                logger.info("[!] " + Utils.getLocalizedString("skipping") + " " + url + " -- "
                        + Utils.getLocalizedString("file.already.exists") + ": " + prettySaveAs);
                observer.downloadExists(ripUrlId, saveAs.toPath());
                return;
            }
        }
        boolean redirected = false;
        int tries = 0; // Number of attempts to download
        do {
            tries += 1;
            try {
                logger.info("    Downloading file: " + url + (tries > 0 ? " Try #" + tries : ""));

                String urlNoQuery = new URI(url.getProtocol(), url.getAuthority(), url.getPath(), null, null).toURL().toExternalForm();
                observer.sendUpdate(STATUS.DOWNLOAD_STARTED, urlNoQuery);

                // Setup HTTP request
                HttpURLConnection huc;
                if (url.getProtocol().equals("https")) {
                    huc = (HttpsURLConnection) url.openConnection();
                } else {
                    huc = (HttpURLConnection) url.openConnection();
                }
                huc.setInstanceFollowRedirects(true);
                // It is important to set both ConnectTimeout and ReadTimeout. If you don't then
                // ripme will wait forever
                // for the server to send data after connecting.
                huc.setConnectTimeout(TIMEOUT);
                huc.setReadTimeout(TIMEOUT);
                huc.setRequestProperty("accept", "*/*");
                if (!referrer.equals("")) {
                    huc.setRequestProperty("Referer", referrer); // Sic
                }
                huc.setRequestProperty("User-agent", AbstractRipper.USER_AGENT);
                StringBuilder cookie = new StringBuilder();
                for (String key : cookies.keySet()) {
                    if (!cookie.toString().equals("")) {
                        cookie.append("; ");
                    }
                    cookie.append(key).append("=").append(cookies.get(key));
                }
                huc.setRequestProperty("Cookie", cookie.toString());
                if (observer.tryResumeDownload()) {
                    if (fileSize != 0) {
                        huc.setRequestProperty("Range", "bytes=" + fileSize + "-");
                    }
                }
                logger.debug(Utils.getLocalizedString("request.properties") + ": " + huc.getRequestProperties());
                huc.connect();

                int statusCode = huc.getResponseCode();
                logger.debug("Status code: " + statusCode);
                // If the server doesn't allow resuming downloads error out
                if (statusCode != 206 && observer.tryResumeDownload() && saveAs.exists()) {
                    // TODO find a better way to handle servers that don't support resuming
                    // downloads then just erroring out
                    observer.downloadErrored(ripUrlId, "Local file exists, resume attempted, but server does not support resuming downloads: "
                            + statusCode + " while downloading " + url.toExternalForm());
                    //throw new IOException(Utils.getLocalizedString("server.doesnt.support.resuming.downloads"));
                    return;
                }
                if (statusCode / 100 == 3) { // 3xx Redirect
                    if (!redirected) {
                        // Don't increment retries on the first redirect
                        tries--;
                        redirected = true;
                    }
                    String location = huc.getHeaderField("Location");
                    url = new URI(location).toURL(); // TODO fix redirect with TokenedUrlGetter
                    logger.debug("Redirect status code {} - redirect to {}", statusCode, location);
                    continue; // retry
                }
                if (statusCode / 100 == 4) { // 4xx errors
                    logger.error("[!] " + Utils.getLocalizedString("nonretriable.status.code") + " " + statusCode
                            + " while downloading from " + url);
                    observer.downloadErrored(ripUrlId, Utils.getLocalizedString("nonretriable.status.code") + " "
                            + statusCode + " while downloading " + url.toExternalForm());
                    return; // Not retriable, drop out.
                }
                if (statusCode / 100 == 5) { // 5xx errors
                    logger.warn("[!] " + Utils.getLocalizedString("retriable.status.code") + " " + statusCode
                            + " while downloading " + url.toExternalForm());
                    throw new HttpStatusException("Retriable status code " + statusCode, statusCode, url.toExternalForm());
                }

                if (huc.getContentLength() == 503 && url.getHost().endsWith("imgur.com")) {
                    // Imgur image with 503 bytes is "404"
                    logger.error("[!] Imgur image is 404 (503 bytes long): " + url);
                    observer.downloadErrored(ripUrlId, "Imgur image is 404: " + url.toExternalForm());
                    return;
                }

                // If the ripper is using the bytes progress bar set bytesTotal to
                // huc.getContentLength()
                if (observer.useByteProgessBar()) {
                    bytesTotal = huc.getContentLength();
                    observer.setBytesTotal(bytesTotal);
                    observer.sendUpdate(STATUS.TOTAL_BYTES, bytesTotal);
                    logger.debug("Size of file at " + url + " = " + bytesTotal + "b");
                }

                // Save file
                InputStream bis;
                bis = new BufferedInputStream(huc.getInputStream());

                // Check if we should get the file ext from the MIME type
                if (getFileExtFromMIME) {
                    String fileExt = URLConnection.guessContentTypeFromStream(bis);
                    if (fileExt != null) {
                        fileExt = fileExt.replaceAll("image/", "");
                        saveAs = new File(saveAs.toString() + "." + fileExt);
                    } else {
                        logger.error("Was unable to get content type from stream");
                        // Try to get the file type from the magic number
                        byte[] magicBytes = new byte[8];
                        bis.read(magicBytes, 0, 5);
                        bis.reset();
                        fileExt = Utils.getEXTFromMagic(magicBytes);
                        if (fileExt != null) {
                            saveAs = new File(saveAs.toString() + "." + fileExt);
                        } else {
                            logger.error(Utils.getLocalizedString("was.unable.to.get.content.type.using.magic.number"));
                            logger.error(
                                    Utils.getLocalizedString("magic.number.was") + ": " + Arrays.toString(magicBytes));
                        }
                    }
                }
                // If we're resuming a download we append data to the existing file
                OutputStream fos = null;
                if (statusCode == 206) {
                    fos = new FileOutputStream(saveAs, true);
                } else {
                    try {
                        fos = new FileOutputStream(saveAs);
                    } catch (FileNotFoundException e) {
                        // We do this because some filesystems have a max name length
                        if (e.getMessage().contains("File name too long")) {
                            logger.error("The filename " + saveAs.getName()
                                    + " is to long to be saved on this file system.");
                            logger.info("Shortening filename");
                            String[] saveAsSplit = saveAs.getName().split("\\.");
                            // Get the file extension so when we shorten the file name we don't cut off the
                            // file extension
                            String fileExt = saveAsSplit[saveAsSplit.length - 1];
                            // The max limit for filenames on Linux with Ext3/4 is 255 bytes
                            logger.info(saveAs.getName().substring(0, 254 - fileExt.length()) + fileExt);
                            String filename = saveAs.getName().substring(0, 254 - fileExt.length()) + "." + fileExt;
                            // We can't just use the new file name as the saveAs because the file name
                            // doesn't include the
                            // users save path, so we get the user save path from the old saveAs
                            saveAs = new File(saveAs.getParentFile().getAbsolutePath() + File.separator + filename);
                            fos = new FileOutputStream(saveAs);
                        } else if (saveAs.getAbsolutePath().length() > 259 && Utils.isWindows()) {
                            // This if is for when the file path has gone above 260 chars which windows does
                            // not allow
                            fos = Files.newOutputStream(
                                    Utils.shortenSaveAsWindows(saveAs.getParentFile().getPath(), saveAs.getName()));
                            assert fos != null: "After shortenSaveAsWindows: " + saveAs.getAbsolutePath();
                        }
                        assert fos != null: e.getStackTrace();
                    }
                }
                byte[] data = new byte[1024 * 256];
                int bytesRead;
                boolean shouldSkipFileDownload = huc.getContentLength() / 1000000 >= 10 && AbstractRipper.isThisATest();
                // If this is a test rip we skip large downloads
                if (shouldSkipFileDownload) {
                    logger.debug("Not downloading whole file because it is over 10mb and this is a test");
                } else {
                    long lastProgressUpdate = 0;
                    long bytesSinceLastProgressUpdate = 0;
                    while ((bytesRead = bis.read(data)) != -1) {
                        if (observer.isPanicked()) {
                            observer.downloadErrored(ripUrlId, Utils.getLocalizedString("download.interrupted"));
                            return;
                        }
                        fos.write(data, 0, bytesRead);
                        bytesSinceLastProgressUpdate += bytesRead;
                        long now = System.currentTimeMillis();
                        if (now > lastProgressUpdate + 200) {
                            lastProgressUpdate = now;
                            observer.sendUpdate(STATUS.CHUNK_BYTES, bytesSinceLastProgressUpdate);
                            if (observer.useByteProgessBar()) {
                                bytesDownloaded += bytesSinceLastProgressUpdate;
                                observer.setBytesCompleted(bytesDownloaded);
                                observer.sendUpdate(STATUS.COMPLETED_BYTES, bytesDownloaded);
                            }
                            bytesSinceLastProgressUpdate = 0;
                        }
                    }
                    if (bytesSinceLastProgressUpdate > 0) {
                        // Flush the remaining bytes read since the last throttled update, otherwise the
                        // tail of every download is silently dropped from the progress/transfer-rate totals.
                        observer.sendUpdate(STATUS.CHUNK_BYTES, bytesSinceLastProgressUpdate);
                        if (observer.useByteProgessBar()) {
                            bytesDownloaded += bytesSinceLastProgressUpdate;
                            observer.setBytesCompleted(bytesDownloaded);
                            observer.sendUpdate(STATUS.COMPLETED_BYTES, bytesDownloaded);
                        }
                    }
                }
                bis.close();
                fos.close();
                break; // Download successful: break out of infinite loop
            } catch (SocketTimeoutException timeoutEx) {
                logger.warn("[!] " + url.toExternalForm() + " timed out (attempt " + tries + "/" + (this.retries + 1) + ")");
            } catch (HttpStatusException hse) {
                logger.debug(Utils.getLocalizedString("http.status.exception"), hse);
                logger.warn("[!] HTTP status " + hse.getStatusCode() + " while downloading from " + hse.getUrl());
                if (hse.getStatusCode() == 404 && Utils.getConfigBoolean("errors.skip404", false)) {
                    observer.downloadErrored(ripUrlId,
                            "HTTP status code " + hse.getStatusCode() + " while downloading " + url.toExternalForm());
                    return;
                }
            } catch (IOException e) {
                if (guessIsENOSPC(e, saveAs)) {
                    logger.debug("IOException", e);
                    observer.downloadErrored(ripUrlId, Utils.getLocalizedString("device.nospace")); // TODO cancel all rips
                    return;
                }
                logger.debug("IOException", e);
                logger.warn("[!] " + Utils.getLocalizedString("exception.while.downloading.file") + ": " + url + " - "
                        + e.getMessage());
            } catch (URISyntaxException e) {
                logger.debug("URISyntaxException", e);
                logger.error("[!] " + Utils.getLocalizedString("exception.while.downloading.file") + ": " + url + " - "
                        + e.getMessage());
                observer.downloadErrored(ripUrlId, Utils.getLocalizedString("exception.while.downloading.file"));
                return;
            } catch (NullPointerException npe) {
                logger.error("[!] " + Utils.getLocalizedString("failed.to.download") + " for URL " + url);
                observer.downloadErrored(ripUrlId,
                        Utils.getLocalizedString("failed.to.download") + " " + url.toExternalForm());
                return;
            }

            if (tries > this.retries) {
                logger.error("[!] " + Utils.getLocalizedString("exceeded.maximum.retries") + " (" + this.retries
                        + ") for URL " + url);
                observer.downloadErrored(ripUrlId,
                        Utils.getLocalizedString("failed.to.download") + " " + url.toExternalForm());
                return;
            } else {
                long backoffMs = (long) (retrySleep * Math.pow(retryBackoffMultiplier, tries - 1));
                logger.info("[!] Retrying download for {} (retry {}/{}) in {}ms", url, tries, this.retries, backoffMs);
                if (backoffMs > 0) {
                    Utils.sleep(backoffMs);
                }
            }

            if (tries > this.retries) {
                logger.error("[!] " + Utils.getLocalizedString("exceeded.maximum.retries") + " (" + this.retries
                        + ") for URL " + url);
                observer.downloadErrored(ripUrlId,
                        Utils.getLocalizedString("failed.to.download") + " " + url.toExternalForm());
                return;
            } else {
                if (retrySleep > 0) {
                    Utils.sleep(retrySleep);
                }
            }

            // get fresh URL for the next attempt
            try {
                url = tokenedUrlGetter.getTokenedUrl();
            } catch (HttpStatusException e) {
                observer.downloadErrored(ripUrlId, "Failed to get URL for " + ripUrlId);
                logger.error("[!] Failed to get URL for " + ripUrlId);
                return; // do not retry
            } catch (IOException | URISyntaxException e) {
                logger.error("[!] Failed to get URL for " + ripUrlId, e);
                observer.downloadErrored(ripUrlId, "Failed to get URL for " + ripUrlId);
                return; // do not retry
            }

        } while (true);
        observer.downloadCompleted(ripUrlId, saveAs.toPath());
        logger.info("[+] Saved " + url + " as " + prettySaveAs);
    }

    @SuppressWarnings("UnnecessaryLocalVariable")
    private boolean guessIsENOSPC(IOException e, File saveAs) {
        // The ENOSPC IOException message is localized in Java, so this only works on English locale systems.
        if (e.getMessage() != null && e.getMessage().matches("No space left on device")) {
            return true;
        }
        // Fallback: check usable space on the filesystem
        try {
            FileStore fs = Files.getFileStore(saveAs.toPath());
            // could check for 0 bytes, but 256 kilobytes is small enough
            int downloadBufferSizeBytes = 1024 * 256;
            boolean notEnoughUsableBytes = fs.getUsableSpace() < downloadBufferSizeBytes;
            return notEnoughUsableBytes;
        } catch (IOException ex) {
            // unable to determine if no space left on device; fall through
        }
        return false;
    }

}
