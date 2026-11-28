package org.gnosco.share2archivetoday.ytdlp

import java.io.IOException

/** The signed media URL stopped working (403/410); a fresh resolve() usually fixes it. */
class UrlExpiredException(val status: Int, url: String) :
    IOException("HTTP Error $status for ${url.substringBefore('?')}")

/** A non-success HTTP status that is not a URL expiry. Message matches yt-dlp's wording. */
class HttpStatusException(val status: Int, url: String) :
    IOException("HTTP Error $status for ${url.substringBefore('?')}")

/**
 * A segment or byte range could not be fetched in full. The download fails instead of
 * publishing a file with holes; partial segments stay on disk for a retry.
 */
class IncompleteTransferException(message: String) : IOException(message)

/** The connection closed before a chunk was complete; retried, then reported as a network error. */
class ShortReadException(message: String) : IOException(message)

/** The stream uses a feature the native engine does not implement (e.g. SAMPLE-AES, live). */
class NativeUnsupportedException(message: String) : IOException(message)

class TransferCancelled : IOException("Download cancelled")
