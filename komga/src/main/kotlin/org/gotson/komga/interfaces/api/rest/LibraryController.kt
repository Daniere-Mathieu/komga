package org.gotson.komga.interfaces.api.rest

import io.github.oshai.kotlinlogging.KotlinLogging
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.gotson.komga.application.tasks.HIGHEST_PRIORITY
import org.gotson.komga.application.tasks.HIGH_PRIORITY
import org.gotson.komga.application.tasks.LOWEST_PRIORITY
import org.gotson.komga.application.tasks.TaskEmitter
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.domain.model.CodedException
import org.gotson.komga.domain.model.DirectoryNotFoundException
import org.gotson.komga.domain.model.DuplicateNameException
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.PathContainedInPath
import org.gotson.komga.domain.model.SearchCondition
import org.gotson.komga.domain.model.SearchContext
import org.gotson.komga.domain.model.SearchOperator
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.domain.service.BookUploader
import org.gotson.komga.domain.service.LibraryLifecycle
import org.gotson.komga.infrastructure.openapi.OpenApiConfiguration
import org.gotson.komga.infrastructure.security.KomgaPrincipal
import org.gotson.komga.infrastructure.web.filePathToUrl
import org.gotson.komga.interfaces.api.rest.dto.LibraryCreationDto
import org.gotson.komga.interfaces.api.rest.dto.LibraryDto
import org.gotson.komga.interfaces.api.rest.dto.LibraryUpdateDto
import org.gotson.komga.interfaces.api.rest.dto.toDomain
import org.gotson.komga.interfaces.api.rest.dto.toDto
import org.springframework.data.domain.Pageable
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import io.swagger.v3.oas.annotations.parameters.RequestBody as OASRequestBody

private val logger = KotlinLogging.logger {}

@RestController
@RequestMapping("api/v1/libraries", produces = [MediaType.APPLICATION_JSON_VALUE])
@Tag(name = OpenApiConfiguration.TagNames.LIBRARIES)
class LibraryController(
  private val taskEmitter: TaskEmitter,
  private val libraryLifecycle: LibraryLifecycle,
  private val libraryRepository: LibraryRepository,
  private val bookRepository: BookRepository,
  private val seriesRepository: SeriesRepository,
  private val bookUploader: BookUploader,
) {
  @GetMapping
  @Operation(
    summary = "List all libraries",
    description = "The libraries are filtered based on the current user's permissions",
  )
  fun getLibraries(
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ): List<LibraryDto> =
    if (principal.user.canAccessAllLibraries()) {
      libraryRepository.findAll()
    } else {
      libraryRepository.findAllByIds(principal.user.sharedLibrariesIds)
    }.sortedBy { it.name.lowercase() }.map { it.toDto(includeRoot = principal.user.isAdmin) }

  @GetMapping("{libraryId}")
  @Operation(summary = "Get details for a single library")
  fun getLibraryById(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @PathVariable libraryId: String,
  ): LibraryDto =
    libraryRepository.findByIdOrNull(libraryId)?.let {
      if (!principal.user.canAccessLibrary(it)) throw ResponseStatusException(HttpStatus.FORBIDDEN)
      it.toDto(includeRoot = principal.user.isAdmin)
    } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

  @PostMapping
  @PreAuthorize("hasRole('ADMIN')")
  @Operation(summary = "Create a library")
  fun addLibrary(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @Valid @RequestBody
    library: LibraryCreationDto,
  ): LibraryDto =
    try {
      libraryLifecycle
        .addLibrary(
          Library(
            name = library.name,
            root = filePathToUrl(library.root),
            importComicInfoBook = library.importComicInfoBook,
            importComicInfoSeries = library.importComicInfoSeries,
            importComicInfoCollection = library.importComicInfoCollection,
            importComicInfoReadList = library.importComicInfoReadList,
            importComicInfoSeriesAppendVolume = library.importComicInfoSeriesAppendVolume,
            importEpubBook = library.importEpubBook,
            importEpubSeries = library.importEpubSeries,
            importMylarSeries = library.importMylarSeries,
            importLocalArtwork = library.importLocalArtwork,
            importBarcodeIsbn = library.importBarcodeIsbn,
            scanForceModifiedTime = library.scanForceModifiedTime,
            scanInterval = library.scanInterval.toDomain(),
            scanOnStartup = library.scanOnStartup,
            scanCbx = library.scanCbx,
            scanPdf = library.scanPdf,
            scanEpub = library.scanEpub,
            scanDirectoryExclusions = library.scanDirectoryExclusions,
            repairExtensions = library.repairExtensions,
            convertToCbz = library.convertToCbz,
            emptyTrashAfterScan = library.emptyTrashAfterScan,
            seriesCover = library.seriesCover.toDomain(),
            hashFiles = library.hashFiles,
            hashPages = library.hashPages,
            hashKoreader = library.hashKoreader,
            analyzeDimensions = library.analyzeDimensions,
            oneshotsDirectory = library.oneshotsDirectory?.ifBlank { null },
            encryptBooks = library.encryptBooks,
          ),
        ).toDto(includeRoot = principal.user.isAdmin)
    } catch (e: Exception) {
      when (e) {
        is FileNotFoundException,
        is DirectoryNotFoundException,
        is DuplicateNameException,
        is PathContainedInPath,
        is BookEncryptionException,
        ->
          throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message)

        else -> throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR)
      }
    }

  @PutMapping("/{libraryId}")
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @Deprecated("Use PATCH /v1/libraries/{libraryId} instead", ReplaceWith("patchOne"))
  @Operation(summary = "Update a library", description = "Use PATCH /api/v1/libraries/{libraryId} instead. Deprecated since 1.3.0.", tags = [OpenApiConfiguration.TagNames.DEPRECATED])
  fun updateLibraryByIdDeprecated(
    @PathVariable libraryId: String,
    @Valid @RequestBody
    library: LibraryUpdateDto,
  ) {
    updateLibraryById(libraryId, library)
  }

  @PatchMapping("/{libraryId}")
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @Operation(summary = "Update a library", description = "You can omit fields you don't want to update")
  fun updateLibraryById(
    @PathVariable libraryId: String,
    @Parameter(description = "Fields to update. You can omit fields you don't want to update.")
    @Valid
    @RequestBody
    library: LibraryUpdateDto,
  ) {
    libraryRepository.findByIdOrNull(libraryId)?.let { existing ->
      val toUpdate =
        with(library) {
          existing.copy(
            id = libraryId,
            name = name ?: existing.name,
            root = root?.let { filePathToUrl(root) } ?: existing.root,
            importComicInfoBook = importComicInfoBook ?: existing.importComicInfoBook,
            importComicInfoSeries = importComicInfoSeries ?: existing.importComicInfoSeries,
            importComicInfoCollection = importComicInfoCollection ?: existing.importComicInfoCollection,
            importComicInfoReadList = importComicInfoReadList ?: existing.importComicInfoReadList,
            importComicInfoSeriesAppendVolume = importComicInfoSeriesAppendVolume ?: existing.importComicInfoSeriesAppendVolume,
            importEpubBook = importEpubBook ?: existing.importEpubBook,
            importEpubSeries = importEpubSeries ?: existing.importEpubSeries,
            importMylarSeries = importMylarSeries ?: existing.importMylarSeries,
            importLocalArtwork = importLocalArtwork ?: existing.importLocalArtwork,
            importBarcodeIsbn = importBarcodeIsbn ?: existing.importBarcodeIsbn,
            scanForceModifiedTime = scanForceModifiedTime ?: existing.scanForceModifiedTime,
            scanInterval = scanInterval?.toDomain() ?: existing.scanInterval,
            scanOnStartup = scanOnStartup ?: existing.scanOnStartup,
            scanCbx = scanCbx ?: existing.scanCbx,
            scanPdf = scanPdf ?: existing.scanPdf,
            scanEpub = scanEpub ?: existing.scanEpub,
            scanDirectoryExclusions = if (isSet("scanDirectoryExclusions")) scanDirectoryExclusions ?: emptySet() else existing.scanDirectoryExclusions,
            repairExtensions = repairExtensions ?: existing.repairExtensions,
            convertToCbz = convertToCbz ?: existing.convertToCbz,
            emptyTrashAfterScan = emptyTrashAfterScan ?: existing.emptyTrashAfterScan,
            seriesCover = seriesCover?.toDomain() ?: existing.seriesCover,
            hashFiles = hashFiles ?: existing.hashFiles,
            hashPages = hashPages ?: existing.hashPages,
            hashKoreader = hashKoreader ?: existing.hashKoreader,
            analyzeDimensions = analyzeDimensions ?: existing.analyzeDimensions,
            oneshotsDirectory = if (isSet("oneshotsDirectory")) oneshotsDirectory?.ifBlank { null } else existing.oneshotsDirectory,
            encryptBooks = encryptBooks ?: existing.encryptBooks,
          )
        }
      try {
        libraryLifecycle.updateLibrary(toUpdate)
      } catch (e: Exception) {
        when (e) {
          is FileNotFoundException,
          is DirectoryNotFoundException,
          is DuplicateNameException,
          is PathContainedInPath,
          is BookEncryptionException,
          ->
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message)

          else -> throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR)
        }
      }
    } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
  }

  @DeleteMapping("/{libraryId}")
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @Operation(summary = "Delete a library")
  fun deleteLibraryById(
    @PathVariable libraryId: String,
  ) {
    libraryRepository.findByIdOrNull(libraryId)?.let {
      libraryLifecycle.deleteLibrary(it)
    } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
  }

  @PostMapping("{libraryId}/scan")
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Scan a library")
  fun libraryScan(
    @PathVariable libraryId: String,
    @RequestParam(required = false) deep: Boolean = false,
  ) {
    libraryRepository.findByIdOrNull(libraryId)?.let { library ->
      taskEmitter.scanLibrary(library.id, deep, HIGHEST_PRIORITY)
    } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
  }

  @PostMapping("{libraryId}/analyze")
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Analyze a library")
  fun libraryAnalyze(
    @PathVariable libraryId: String,
  ) {
    val books =
      bookRepository
        .findAll(
          SearchCondition.LibraryId(SearchOperator.Is(libraryId)),
          SearchContext.empty(),
          Pageable.unpaged(),
        ).content
    taskEmitter.analyzeBook(books, HIGH_PRIORITY)
  }

  @PostMapping("{libraryId}/metadata/refresh")
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Refresh metadata for a library")
  fun libraryRefreshMetadata(
    @PathVariable libraryId: String,
  ) {
    val books =
      bookRepository
        .findAll(
          SearchCondition.LibraryId(SearchOperator.Is(libraryId)),
          SearchContext.empty(),
          Pageable.unpaged(),
        ).content
    taskEmitter.refreshBookMetadata(books, priority = HIGH_PRIORITY)
    taskEmitter.refreshBookLocalArtwork(books, priority = HIGH_PRIORITY)
    taskEmitter.refreshSeriesLocalArtwork(seriesRepository.findAllIdsByLibraryId(libraryId), priority = HIGH_PRIORITY)
  }

  @PostMapping("{libraryId}/empty-trash")
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Empty trash for a library")
  fun libraryEmptyTrash(
    @PathVariable libraryId: String,
  ) {
    libraryRepository.findByIdOrNull(libraryId)?.let { library ->
      taskEmitter.emptyTrash(library.id, HIGH_PRIORITY)
    } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
  }

  @PostMapping("{libraryId}/books", consumes = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(
    summary = "Upload a book to a library",
    description = "The body of the request is the content of the file. The book is added to an existing series using `seriesId`, or to a folder at the root of the library using `folder`, which is created if necessary.",
    requestBody = OASRequestBody(required = true, content = [Content(mediaType = MediaType.APPLICATION_OCTET_STREAM_VALUE, schema = Schema(type = "string", format = "binary"))]),
  )
  @ApiResponse(responseCode = "202", description = "Book uploaded, it will be added to the library in the background", content = [Content()])
  @ApiResponse(responseCode = "409", description = "A file with the same name already exists", content = [Content()])
  fun uploadBook(
    @PathVariable libraryId: String,
    @Parameter(description = "Name of the file, with its extension") @RequestParam fileName: String,
    @RequestParam(required = false) seriesId: String?,
    @RequestParam(required = false) folder: String?,
    request: HttpServletRequest,
  ) {
    try {
      val library = libraryRepository.findByIdOrNull(libraryId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
      if ((seriesId == null) == (folder == null)) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Either seriesId or folder must be set")
      if (seriesId != null) {
        val series = seriesRepository.findByIdOrNull(seriesId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        bookUploader.uploadToSeries(library, series, fileName, request.inputStream)
      } else if (folder != null) {
        bookUploader.uploadToFolder(library, folder, fileName, request.inputStream)
      }
    } catch (e: CodedException) {
      logger.warn { "Could not upload book: ${e.message}" }
      discardContent(request)
      throw ResponseStatusException(if (e.code == "ERR_1021") HttpStatus.CONFLICT else HttpStatus.BAD_REQUEST, e.code)
    } catch (e: ResponseStatusException) {
      discardContent(request)
      throw e
    }
  }

  /**
   * Browsers can only get the response once the request is completely sent, they would report a network error otherwise.
   */
  private fun discardContent(request: HttpServletRequest) {
    try {
      request.inputStream.copyTo(OutputStream.nullOutputStream())
    } catch (_: IOException) {
      // the client is gone
    }
  }

  @PostMapping("{libraryId}/decrypt-books")
  @PreAuthorize("hasRole('ADMIN')")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Decrypt books of a library", description = "Decrypt all the encrypted books of a library. Encryption must be disabled for the library.")
  fun libraryDecryptBooks(
    @PathVariable libraryId: String,
  ) {
    libraryRepository.findByIdOrNull(libraryId)?.let { library ->
      if (library.encryptBooks) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Encryption must be disabled for the library before decrypting its books")
      taskEmitter.findBooksToDecrypt(library, LOWEST_PRIORITY)
    } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
  }
}
