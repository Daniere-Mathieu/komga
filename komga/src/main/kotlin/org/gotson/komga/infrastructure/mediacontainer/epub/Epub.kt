package org.gotson.komga.infrastructure.mediacontainer.epub

import org.apache.commons.compress.archivers.zip.ZipFile
import org.gotson.komga.domain.model.MediaUnsupportedException
import org.gotson.komga.infrastructure.mediacontainer.BookFileReader
import org.gotson.komga.infrastructure.util.getEntryInputStream
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.nio.file.Path
import java.nio.file.Paths

data class EpubPackage(
  val zip: ZipFile,
  val opfDoc: Document,
  val opfDir: Path?,
  val manifest: Map<String, ManifestItem>,
)

inline fun <R> BookFileReader.epub(
  path: Path,
  block: (EpubPackage) -> R,
): R =
  openZip(path).use { zip ->
    val opfFile = zip.getPackagePath()
    val opfDoc = zip.getEntryInputStream(opfFile)?.use { Jsoup.parse(it, null, "", Parser.xmlParser()) } ?: throw MediaUnsupportedException("Could not open OPF resource")
    val opfDir = Paths.get(opfFile).parent
    block(EpubPackage(zip, opfDoc, opfDir, opfDoc.getManifest()))
  }

/**
 * Returns the zip entry path of the Epub package file
 */
fun ZipFile.getPackagePath(): String =
  getEntryInputStream("META-INF/container.xml")
    ?.use { Jsoup.parse(it, null, "", Parser.xmlParser()) }
    ?.getElementsByTag("rootfile")
    ?.first()
    ?.attr("full-path") ?: throw MediaUnsupportedException("META-INF/container.xml does not contain rootfile tag")

/**
 * Returns the content of the Epub package file as a [String]
 */
fun BookFileReader.getPackageFileContent(path: Path): String? =
  openZip(path).use { zip ->
    try {
      zip.getEntryInputStream(zip.getPackagePath())?.reader()?.use { it.readText() }
    } catch (e: Exception) {
      null
    }
  }
