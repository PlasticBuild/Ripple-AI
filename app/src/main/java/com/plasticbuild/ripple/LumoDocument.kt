package com.plasticbuild.ripple

import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/** Original non-PDF bytes for local tools and explicit file actions, never model prompt data. */
internal class LumoDocument private constructor(private val data: ByteArray, val mime: String) {
    val size: Int get() = data.size
    val bytes: ByteArray get() = data.copyOf()
    val id: String = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    /** Recognize only raster originals supported by the photo importer. This is a
     * bounded classification of immutable local bytes, not upload authorization.
     * The decoded image still goes through the normal sanitized-JPEG validation. */
    internal fun isRasterPhotoOriginal(): Boolean {
        fun ascii(offset: Int, expected: String): Boolean = data.size >= offset + expected.length &&
            expected.indices.all { (data[offset + it].toInt() and 255) == expected[it].code }
        fun byte(index: Int, expected: Int) = data.size > index && (data[index].toInt() and 255) == expected
        return when (mime) {
            "image/jpeg" -> byte(0, 255) && byte(1, 216) && byte(2, 255)
            "image/png" -> byte(0, 137) && ascii(1, "PNG") && byte(4, 13) && byte(5, 10) && byte(6, 26) && byte(7, 10)
            "image/gif" -> ascii(0, "GIF87a") || ascii(0, "GIF89a")
            "image/webp" -> ascii(0, "RIFF") && ascii(8, "WEBP")
            "image/bmp" -> ascii(0, "BM")
            "image/heic", "image/heif" -> ascii(4, "ftyp") &&
                (ascii(8, "heic") || ascii(8, "heix") || ascii(8, "hevc") || ascii(8, "hevx") || ascii(8, "mif1") || ascii(8, "msf1"))
            "image/avif" -> ascii(4, "ftyp") && (ascii(8, "avif") || ascii(8, "avis"))
            else -> false
        }
    }

    override fun equals(other: Any?) = other is LumoDocument && id == other.id && size == other.size && mime == other.mime
    override fun hashCode() = 31 * id.hashCode() + mime.hashCode()

    companion object {
        // BEGIN PINNED VERT FORMAT MIME BRIDGE
        // VERT 91091a1b91a518566afe3980f7e0e31cd340f57d; declarations, not content validation.
        private val conversionExtensions = mapOf(
            "3fr" to "application/x-ripple-image",
            "3g2" to "video/3gpp2",
            "3gp" to "video/3gpp",
            "a" to "application/x-ripple-image",
            "aac" to "audio/aac",
            "aai" to "application/x-ripple-image",
            "ac3" to "audio/ac3",
            "ai" to "application/x-ripple-image",
            "aif" to "audio/aiff",
            "aifc" to "audio/aiff",
            "aiff" to "audio/aiff",
            "alac" to "audio/mp4",
            "amv" to "video/x-amv",
            "ani" to "application/x-ripple-image",
            "apng" to "image/apng",
            "art" to "application/x-ripple-image",
            "arw" to "application/x-ripple-image",
            "asf" to "video/x-ms-asf",
            "au" to "audio/basic",
            "avi" to "video/x-msvideo",
            "avs" to "application/x-ripple-image",
            "b" to "application/x-ripple-image",
            "bgr" to "application/x-ripple-image",
            "bgra" to "application/x-ripple-image",
            "bgro" to "application/x-ripple-image",
            "bmp2" to "application/x-ripple-image",
            "bmp3" to "application/x-ripple-image",
            "brf" to "application/x-ripple-image",
            "caf" to "audio/x-caf",
            "cal" to "application/x-ripple-image",
            "cals" to "application/x-ripple-image",
            "cin" to "application/x-ripple-image",
            "cip" to "application/x-ripple-image",
            "cmyk" to "application/x-ripple-image",
            "cmyka" to "application/x-ripple-image",
            "cr2" to "application/x-ripple-image",
            "cr3" to "application/x-ripple-image",
            "crw" to "application/x-ripple-image",
            "cur" to "image/vnd.microsoft.icon",
            "dcm" to "application/dicom",
            "dcr" to "application/x-ripple-image",
            "dcx" to "application/x-ripple-image",
            "dds" to "application/x-ripple-image",
            "dff" to "audio/x-dff",
            "divx" to "video/x-msvideo",
            "dng" to "application/x-ripple-image",
            "docbook" to "application/docbook+xml",
            "dpx" to "application/x-ripple-image",
            "dsd" to "audio/x-dsd",
            "dsf" to "audio/x-dsf",
            "dxt1" to "application/x-ripple-image",
            "dxt5" to "application/x-ripple-image",
            "epi" to "application/x-ripple-image",
            "eps" to "application/postscript",
            "eps2" to "application/x-ripple-image",
            "eps3" to "application/x-ripple-image",
            "epsf" to "application/x-ripple-image",
            "epsi" to "application/x-ripple-image",
            "ept" to "application/x-ripple-image",
            "ept2" to "application/x-ripple-image",
            "ept3" to "application/x-ripple-image",
            "erf" to "application/x-ripple-image",
            "exr" to "application/x-ripple-image",
            "f4v" to "video/mp4",
            "farbfeld" to "application/x-ripple-image",
            "fax" to "application/x-ripple-image",
            "ff" to "application/x-ripple-image",
            "fit" to "application/x-ripple-image",
            "fits" to "application/x-ripple-image",
            "fl32" to "application/x-ripple-image",
            "flac" to "audio/flac",
            "flv" to "video/x-flv",
            "fts" to "application/x-ripple-image",
            "ftxt" to "application/x-ripple-image",
            "g" to "application/x-ripple-image",
            "g3" to "application/x-ripple-image",
            "g4" to "application/x-ripple-image",
            "gif87" to "application/x-ripple-image",
            "gray" to "application/x-ripple-image",
            "graya" to "application/x-ripple-image",
            "group4" to "application/x-ripple-image",
            "gxf" to "application/gxf",
            "h264" to "video/h264",
            "hdr" to "application/x-ripple-image",
            "hrz" to "application/x-ripple-image",
            "icb" to "application/x-ripple-image",
            "icns" to "application/x-ripple-image",
            "ico" to "image/vnd.microsoft.icon",
            "icon" to "application/x-ripple-image",
            "info" to "application/x-ripple-image",
            "ipl" to "application/x-ripple-image",
            "isobrl" to "application/x-ripple-image",
            "isobrl6" to "application/x-ripple-image",
            "j2c" to "application/x-ripple-image",
            "j2k" to "application/x-ripple-image",
            "jfif" to "image/jpeg",
            "jng" to "application/x-ripple-image",
            "jpc" to "application/x-ripple-image",
            "jpe" to "image/jpeg",
            "jpm" to "application/x-ripple-image",
            "jps" to "application/x-ripple-image",
            "jxl" to "image/jxl",
            "m2ts" to "video/mp2t",
            "m4a" to "audio/mp4",
            "m4b" to "audio/mp4",
            "m4v" to "video/mp4",
            "map" to "application/x-ripple-image",
            "mat" to "application/x-ripple-image",
            "mef" to "application/x-ripple-image",
            "miff" to "application/x-ripple-image",
            "mkv" to "video/x-matroska",
            "mng" to "application/x-ripple-image",
            "mogg" to "audio/ogg",
            "mono" to "application/x-ripple-image",
            "mos" to "application/x-ripple-image",
            "mov" to "video/quicktime",
            "mp1" to "audio/mpeg",
            "mp2" to "audio/mpeg",
            "mp3" to "audio/mpeg",
            "mp4" to "video/mp4",
            "mpc" to "audio/x-musepack",
            "mpeg" to "video/mpeg",
            "mpg" to "video/mpeg",
            "mpo" to "application/x-ripple-image",
            "mqa" to "audio/x-mqa",
            "mrw" to "application/x-ripple-image",
            "mts" to "video/mp2t",
            "mtv" to "application/x-ripple-image",
            "mxf" to "application/mxf",
            "nef" to "application/x-ripple-image",
            "nrw" to "application/x-ripple-image",
            "nut" to "video/x-nut",
            "o" to "application/x-ripple-image",
            "oga" to "audio/ogg",
            "ogg" to "audio/ogg",
            "ogv" to "video/ogg",
            "ogx" to "application/ogg",
            "opus" to "audio/opus",
            "orf" to "application/x-ripple-image",
            "otb" to "application/x-ripple-image",
            "pal" to "application/x-ripple-image",
            "palm" to "application/x-ripple-image",
            "pcd" to "application/x-ripple-image",
            "pcds" to "application/x-ripple-image",
            "pcl" to "application/x-ripple-image",
            "pct" to "application/x-ripple-image",
            "pcx" to "application/x-ripple-image",
            "pdb" to "application/x-ripple-image",
            "pef" to "application/x-ripple-image",
            "pfm" to "application/x-ripple-image",
            "pgx" to "application/x-ripple-image",
            "phm" to "application/x-ripple-image",
            "picon" to "application/x-ripple-image",
            "pict" to "application/x-ripple-image",
            "pjpeg" to "application/x-ripple-image",
            "png00" to "application/x-ripple-image",
            "png24" to "application/x-ripple-image",
            "png32" to "application/x-ripple-image",
            "png48" to "application/x-ripple-image",
            "png64" to "application/x-ripple-image",
            "png8" to "application/x-ripple-image",
            "ps" to "application/x-ripple-image",
            "ps2" to "application/x-ripple-image",
            "ps3" to "application/x-ripple-image",
            "psb" to "application/x-ripple-image",
            "ptif" to "application/x-ripple-image",
            "qoa" to "audio/x-qoa",
            "qoi" to "application/x-ripple-image",
            "r" to "application/x-ripple-image",
            "raf" to "application/x-ripple-image",
            "ras" to "application/x-ripple-image",
            "raw" to "application/x-ripple-image",
            "rgb" to "application/x-ripple-image",
            "rgba" to "application/x-ripple-image",
            "rgbo" to "application/x-ripple-image",
            "rgf" to "application/x-ripple-image",
            "rm" to "application/vnd.rn-realmedia",
            "rmvb" to "application/vnd.rn-realmedia-vbr",
            "rst" to "text/x-rst",
            "rw2" to "application/x-ripple-image",
            "sgi" to "application/x-ripple-image",
            "six" to "application/x-ripple-image",
            "sixel" to "application/x-ripple-image",
            "sparse-color" to "application/x-ripple-image",
            "sr2" to "application/x-ripple-image",
            "srf" to "application/x-ripple-image",
            "srw" to "application/x-ripple-image",
            "strimg" to "application/x-ripple-image",
            "sun" to "application/x-ripple-image",
            "svgz" to "image/svg+xml",
            "swf" to "application/x-shockwave-flash",
            "tga" to "application/x-ripple-image",
            "tiff64" to "application/x-ripple-image",
            "ts" to "video/mp2t",
            "ubrl" to "application/x-ripple-image",
            "ubrl6" to "application/x-ripple-image",
            "uil" to "application/x-ripple-image",
            "uyvy" to "application/x-ripple-image",
            "vda" to "application/x-ripple-image",
            "vicar" to "application/x-ripple-image",
            "viff" to "application/x-ripple-image",
            "vips" to "application/x-ripple-image",
            "vob" to "video/mpeg",
            "voc" to "audio/x-voc",
            "vst" to "application/x-ripple-image",
            "wav" to "audio/wav",
            "wbmp" to "application/x-ripple-image",
            "webm" to "video/webm",
            "wma" to "audio/x-ms-wma",
            "wmv" to "video/x-ms-wmv",
            "wpg" to "application/x-ripple-image",
            "xbm" to "application/x-ripple-image",
            "xcf" to "application/x-ripple-image",
            "xpm" to "application/x-ripple-image",
            "xv" to "application/x-ripple-image",
            "ycbcr" to "application/x-ripple-image",
            "ycbcra" to "application/x-ripple-image",
            "yuv" to "application/x-ripple-image",
        )
        // END PINNED VERT FORMAT MIME BRIDGE
        private val extensions = mapOf(
            "doc" to "application/msword",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xls" to "application/vnd.ms-excel",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "ppt" to "application/vnd.ms-powerpoint",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "odt" to "application/vnd.oasis.opendocument.text",
            "ods" to "application/vnd.oasis.opendocument.spreadsheet",
            "odp" to "application/vnd.oasis.opendocument.presentation",
            "odg" to "application/vnd.oasis.opendocument.graphics",
            "pages" to "application/vnd.apple.pages",
            "wpd" to "application/vnd.wordperfect",
            "wps" to "application/vnd.ms-works",
            "pub" to "application/x-mspublisher",
            "vsd" to "application/vnd.visio",
            "vsdx" to "application/vnd.ms-visio.drawing",
            "xps" to "application/vnd.ms-xpsdocument",
            "oxps" to "application/oxps",
            "rtf" to "application/rtf",
            "epub" to "application/epub+zip",
            "mobi" to "application/x-mobipocket-ebook",
            "fb2" to "application/x-fictionbook+xml",
            "cbz" to "application/vnd.comicbook+zip",
            "cbr" to "application/vnd.comicbook-rar",
            "eml" to "message/rfc822",
            "msg" to "application/vnd.ms-outlook",
            "zip" to "application/zip",
            "bin" to "application/octet-stream", "part" to "application/octet-stream",
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png",
            "gif" to "image/gif", "webp" to "image/webp", "bmp" to "image/bmp",
            "tif" to "image/tiff", "tiff" to "image/tiff", "heic" to "image/heic",
            "heif" to "image/heif", "avif" to "image/avif", "svg" to "image/svg+xml",
            "jp2" to "image/jp2", "jpx" to "image/jpx", "jxr" to "image/jxr",
            "psd" to "image/vnd.adobe.photoshop", "pnm" to "image/x-portable-anymap",
            "pbm" to "image/x-portable-bitmap", "pgm" to "image/x-portable-graymap",
            "ppm" to "image/x-portable-pixmap", "pam" to "image/x-portable-arbitrarymap",
            "txt" to "text/plain", "md" to "text/markdown", "markdown" to "text/markdown",
            "csv" to "text/csv", "tsv" to "text/tab-separated-values",
            "json" to "application/json", "xml" to "application/xml",
            "html" to "text/html", "htm" to "text/html",
            "pem" to "application/x-pem-file", "key" to "application/pkcs8",
            "p12" to "application/x-pkcs12", "pfx" to "application/x-pkcs12",
            "crt" to "application/pkix-cert", "cer" to "application/pkix-cert",
            "log" to "text/plain", "yaml" to "text/plain", "yml" to "text/plain",
            "py" to "text/plain", "js" to "text/plain", "kt" to "text/plain", "java" to "text/plain",
        ) + conversionExtensions
        private val aliases = mapOf(
            "image/jpg" to "image/jpeg", "image/x-ms-bmp" to "image/bmp",
            "image/x-photoshop" to "image/vnd.adobe.photoshop",
            "text/rtf" to "application/rtf", "text/xml" to "application/xml",
            "application/x-zip-compressed" to "application/zip",
            "application/x-cbz" to "application/vnd.comicbook+zip",
            "application/x-cbr" to "application/vnd.comicbook-rar",
        )
        private val allowed = extensions.values.toSet()
        val fileTypes: Array<String> get() = allowed.sorted().toTypedArray()

        fun canonicalMime(value: String): String? {
            if (value.length > 160 || value.any(Char::isISOControl)) return null
            val normalized = value.substringBefore(';').trim().lowercase(Locale.ROOT)
            val canonical = aliases[normalized] ?: normalized
            return canonical.takeIf { it in allowed }
        }

        fun mimeForImport(mime: String, name: String): String? =
            extensions[name.substringAfterLast('.', "").lowercase(Locale.ROOT)] ?: canonicalMime(mime)

        fun fromBytes(bytes: ByteArray, mime: String): LumoDocument {
            require(bytes.size <= LumoAttachments.MAX_FILE_BYTES) { "Choose a file smaller than 12 MB." }
            val checked = requireNotNull(canonicalMime(mime)) { "This document type is not supported by the local tools." }
            return LumoDocument(bytes.copyOf(), checked)
        }
        /** Borrow the stream; no caller-owned byte array can become the private payload. */
        internal fun fromStream(input: InputStream, expectedBytes: Int, mime: String,
            checkCurrent: () -> Unit = {}): LumoDocument {
            require(expectedBytes in 0..LumoAttachments.MAX_FILE_BYTES) { "Choose a file smaller than 12 MB." }
            val checked = requireNotNull(canonicalMime(mime)) { "This document type is not supported by the local tools." }
            val result = LumoDocument(ChatStorageStreams.readPrivateExact(input, expectedBytes, checkCurrent), checked)
            checkCurrent()
            return result
        }
    }
}
