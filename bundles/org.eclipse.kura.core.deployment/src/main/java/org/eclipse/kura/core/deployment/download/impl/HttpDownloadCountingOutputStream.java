/*******************************************************************************
 * Copyright (c) 2011, 2020 Eurotech and/or its affiliates and others
 * 
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 * 
 * SPDX-License-Identifier: EPL-2.0
 * 
 * Contributors:
 *  Eurotech
 *******************************************************************************/
package org.eclipse.kura.core.deployment.download.impl;

import org.apache.commons.io.input.BoundedInputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.PasswordAuthentication;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.kura.KuraConnectException;
import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;
import org.eclipse.kura.core.deployment.DownloadStatus;
import org.eclipse.kura.core.deployment.download.DownloadCountingOutputStream;
import org.eclipse.kura.core.deployment.download.DownloadOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HttpDownloadCountingOutputStream extends GenericDownloadCountingOutputStream
        implements DownloadCountingOutputStream {

    private static final Logger s_logger = LoggerFactory.getLogger(HttpDownloadCountingOutputStream.class);

    private ExecutorService executor;
    private Future<Void> future;
    private final long maxDownloadSizeBytes;

    public HttpDownloadCountingOutputStream(DownloadOptions downloadOptions) {
        super(downloadOptions);
        setBufferSize(this.options.getBlockSize());
        setResolution(this.options.getNotifyBlockSize());
        setBlockDelay(this.options.getBlockDelay());
        setConnectTimeout(this.options.getTimeout());
        this.maxDownloadSizeBytes = downloadOptions.getMaxDownloadSizeBytes();
    }

    @Override
    public void cancelDownload() throws Exception {
        if (this.executor != null && this.future != null) {
            this.future.cancel(true);
            this.executor.shutdownNow();

            postProgressEvent(this.options.getClientId(), getByteCount(), this.totalBytes, DownloadStatus.CANCELLED,
                    "Download cancelled");
        }
    }

    @Override
    public void startWork() throws KuraException {

        this.executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

        this.future = this.executor.submit(new Callable<Void>() {

            @Override
            public Void call() throws Exception {
                boolean shouldAuthenticate = false;
                try {
                    shouldAuthenticate = HttpDownloadCountingOutputStream.this.options.getUsername() != null
                            && HttpDownloadCountingOutputStream.this.options.getPassword() != null
                            && !(HttpDownloadCountingOutputStream.this.options.getUsername().trim().isEmpty()
                                    && !HttpDownloadCountingOutputStream.this.options.getPassword().trim().isEmpty());

                    if (shouldAuthenticate) {
                        Authenticator.setDefault(new Authenticator() {

                            @Override
                            protected PasswordAuthentication getPasswordAuthentication() {
                                return new PasswordAuthentication(
                                        HttpDownloadCountingOutputStream.this.options.getUsername(),
                                        HttpDownloadCountingOutputStream.this.options.getPassword().toCharArray());
                            }
                        });
                    }

                    HttpURLConnection.setFollowRedirects(false);
                    URLConnection urlConnection = getUrlConnection(HttpDownloadCountingOutputStream.this.downloadURL);

                    HttpDownloadCountingOutputStream.this.is = BoundedInputStream.builder()
                            .setInputStream(urlConnection.getInputStream())
                            // Read at most one byte beyond the allowed size to distinguish exact EOF.
                            .setMaxCount(HttpDownloadCountingOutputStream.this.maxDownloadSizeBytes > 0 && HttpDownloadCountingOutputStream.this.maxDownloadSizeBytes < Long.MAX_VALUE
                                    ? HttpDownloadCountingOutputStream.this.maxDownloadSizeBytes + 1 : HttpDownloadCountingOutputStream.this.maxDownloadSizeBytes)
                            .setOnMaxCount((max, count) -> throwDownloadSizeExceeded())
                            .get();

                    String s = urlConnection.getHeaderField("Content-Length");
                    s_logger.info("Content-lenght: " + s);

                    setTotalBytes(s != null ? Long.parseLong(s) : -1);
                    checkDownloadSize(getTotalBytes());
                    postProgressEvent(HttpDownloadCountingOutputStream.this.options.getClientId(), 0,
                            HttpDownloadCountingOutputStream.this.totalBytes, DownloadStatus.IN_PROGRESS, null);

                    int bufferSize = getBufferSize();

                    if (bufferSize == 0 && getTotalBytes() > 0) {
                        int newSize = Math.round(HttpDownloadCountingOutputStream.this.totalBytes / 100F + 1F);
                        bufferSize = newSize;
                        setBufferSize(newSize);
                    } else if (bufferSize == 0) {
                        int newSize = 1024 * 4;
                        bufferSize = newSize;
                        setBufferSize(newSize);
                    }

                    long numBytes = IOUtils.copyLarge(HttpDownloadCountingOutputStream.this.is,
                            HttpDownloadCountingOutputStream.this, new byte[bufferSize]);
                    postProgressEvent(HttpDownloadCountingOutputStream.this.options.getClientId(), numBytes,
                            HttpDownloadCountingOutputStream.this.totalBytes, DownloadStatus.COMPLETED, null);

                } catch (IOException e) {
                    String diagnostic = describeDownloadFailure(e);
                    postProgressEvent(HttpDownloadCountingOutputStream.this.options.getClientId(), getByteCount(),
                            HttpDownloadCountingOutputStream.this.totalBytes, DownloadStatus.FAILED, diagnostic);
                    // JDK transport exception text can include the full source URL and is also logged by the caller.
                    throw new KuraConnectException(diagnostic);
                } finally {
                    if (HttpDownloadCountingOutputStream.this.is != null) {
                        try {
                            HttpDownloadCountingOutputStream.this.is.close();
                        } catch (IOException e) {
                        }
                    }
                    try {
                        close();
                    } catch (IOException e) {
                    }
                    if (shouldAuthenticate) {
                        Authenticator.setDefault(null);
                    }
                }

                return null;
            }

        });

        try {
            this.future.get();
        } catch (ExecutionException ex) {
            throw new KuraException(KuraErrorCode.INTERNAL_ERROR, ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new KuraException(KuraErrorCode.INTERNAL_ERROR, ex);
        }
    }

    private URLConnection getUrlConnection(String downloadUrlString) throws IOException {
        URL localUrl = new URL(downloadUrlString);
        URLConnection urlConnection = openConnection(localUrl);
        int connectTimeout = getConnectTimeout();
        int readTimeout = getPropReadTimeout();
        urlConnection.setConnectTimeout(connectTimeout);
        urlConnection.setReadTimeout(readTimeout);

        // getResponseCode() can perform the HTTPS handshake. Configure Kura's
        // socket factory before the first operation that connects to the server.
        testConnectionProtocol(urlConnection);

        HttpURLConnection httpConnection = (HttpURLConnection) urlConnection;
        int responseCode;
        try {
            responseCode = httpConnection.getResponseCode();
        } catch (SSLException e) {
            throw new DownloadFailure("TLS handshake failed for " + localUrl.getHost());
        }
        if (responseCode >= HttpURLConnection.HTTP_BAD_REQUEST) {
            httpConnection.disconnect();
            throw new DownloadFailure("Download server returned HTTP " + responseCode);
        }
        if (responseCode == HttpURLConnection.HTTP_MOVED_TEMP || responseCode == HttpURLConnection.HTTP_MOVED_PERM
                || responseCode == HttpURLConnection.HTTP_SEE_OTHER) {
            String newLocation = urlConnection.getHeaderField("Location");
            if (StringUtils.isNotEmpty(newLocation)) {
                return getUrlConnection(newLocation);
            } else {
                throw new DownloadFailure("Download redirect has no target");
            }
        }
        return urlConnection;
    }

    protected URLConnection openConnection(URL localUrl) throws IOException {
        return localUrl.openConnection();
    }

    private void testConnectionProtocol(URLConnection urlConnection) throws IOException {
        try {
            if (urlConnection instanceof HttpsURLConnection) {
                ((HttpsURLConnection) urlConnection).setSSLSocketFactory(this.sslManagerService.getSSLSocketFactory());
            } else if (!(urlConnection instanceof HttpURLConnection)) {
                throw new DownloadFailure("The request URL is not supported");
            }
        } catch (GeneralSecurityException e) {
            throw new DownloadFailure("TLS configuration failed");
        }
    }

    private static String describeDownloadFailure(IOException failure) {
        return switch (failure) {
            case DownloadFailure known -> known.getMessage();
            case MalformedURLException ignored -> "The request URL is invalid";
            case UnknownHostException ignored -> "Download server name could not be resolved";
            case ConnectException ignored -> "Could not connect to the download server";
            case SocketTimeoutException ignored -> "Download connection or read timed out";
            case SSLException ignored -> "TLS communication with the download server failed";
            default -> "Download I/O failed";
        };
    }

    private void checkDownloadSize(long size) throws IOException {
        if (this.maxDownloadSizeBytes >= 0 && size > this.maxDownloadSizeBytes) {
            throwDownloadSizeExceeded();
        }
    }

    private void throwDownloadSizeExceeded() throws IOException {
        throw new DownloadFailure("Download size exceeds maximum limit of " + this.maxDownloadSizeBytes + " bytes");
    }

    private static final class DownloadFailure extends IOException {

        private static final long serialVersionUID = 1L;

        private DownloadFailure(String diagnostic) {
            super(diagnostic);
        }
    }

}
