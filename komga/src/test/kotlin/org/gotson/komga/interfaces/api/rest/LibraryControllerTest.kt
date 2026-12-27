package org.gotson.komga.interfaces.api.rest

import com.ninjasquad.springmockk.MockkBean
import org.assertj.core.api.Assertions.assertThat
import org.gotson.komga.application.tasks.TaskEmitter
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.persistence.LibraryRepository
import org.hamcrest.Matchers
import org.hamcrest.Matchers.hasItems
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.http.MediaType
import org.springframework.security.test.context.support.WithAnonymousUser
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

@SpringBootTest
@AutoConfigureMockMvc(printOnlyOnFailure = false)
class LibraryControllerTest(
  @Autowired private val mockMvc: MockMvc,
  @Autowired private val libraryRepository: LibraryRepository,
) {
  // tasks would run in the background while the libraries are deleted
  @MockkBean(relaxed = true)
  private lateinit var taskEmitter: TaskEmitter

  private val route = "/api/v1/libraries"

  private val library = makeLibrary(path = "file:/library1", id = "1")

  @BeforeEach
  fun `setup library`() {
    libraryRepository.insert(library)
  }

  @AfterEach
  fun `teardown library`() {
    libraryRepository.deleteAll()
  }

  @Nested
  inner class AnonymousUser {
    @Test
    @WithAnonymousUser
    fun `given anonymous user when getAll then return unauthorized`() {
      mockMvc
        .get(route)
        .andExpect { status { isUnauthorized() } }
    }

    @Test
    @WithAnonymousUser
    fun `given anonymous user when addOne then return unauthorized`() {
      // language=JSON
      val jsonString = """{"name":"test", "root": "C:\\Temp"}"""

      mockMvc
        .post(route) {
          contentType = MediaType.APPLICATION_JSON
          content = jsonString
        }.andExpect { status { isUnauthorized() } }
    }
  }

  @Nested
  inner class UserRoles {
    @Test
    @WithMockCustomUser
    fun `given user with access to all libraries when getAll then return ok`() {
      mockMvc
        .get(route)
        .andExpect { status { isOk() } }
    }

    @Test
    @WithMockUser
    fun `given user with USER role when addOne then return forbidden`() {
      // language=JSON
      val jsonString = """{"name":"test", "root": "C:\\Temp"}"""

      mockMvc
        .post(route) {
          contentType = MediaType.APPLICATION_JSON
          content = jsonString
        }.andExpect { status { isForbidden() } }
    }
  }

  @Nested
  inner class LimitedUser {
    @Test
    @WithMockCustomUser(sharedAllLibraries = false, sharedLibraries = ["1"])
    fun `given user with access to a single library when getAll then only gets this library`() {
      mockMvc
        .get(route)
        .andExpect {
          status { isOk() }
          jsonPath("$.length()") { value(1) }
          jsonPath("$[0].id") { value(1) }
        }
    }
  }

  @Nested
  inner class DtoRootSanitization {
    @Test
    @WithMockCustomUser
    fun `given regular user when getting libraries then root is hidden`() {
      mockMvc
        .get(route)
        .andExpect {
          status { isOk() }
          jsonPath("$[0].root") { value("") }
        }

      mockMvc
        .get("$route/${library.id}")
        .andExpect {
          status { isOk() }
          jsonPath("$.root") { value("") }
        }
    }

    @Test
    @WithMockCustomUser(roles = ["ADMIN"])
    fun `given admin user when getting books then root is available`() {
      mockMvc
        .get(route)
        .andExpect {
          status { isOk() }
          jsonPath("$[0].root") { value(Matchers.containsString("library1")) }
        }

      mockMvc
        .get("$route/${library.id}")
        .andExpect {
          status { isOk() }
          jsonPath("$.root") { value(Matchers.containsString("library1")) }
        }
    }
  }

  @Nested
  inner class DirectoryExclusions {
    @Test
    @WithMockCustomUser
    fun `given library with exclusions when getting libraries then exclusions are present`() {
      libraryRepository.update(library.copy(scanDirectoryExclusions = setOf("test", "value")))

      mockMvc
        .get(route)
        .andExpect {
          status { isOk() }
          jsonPath("$[0].scanDirectoryExclusions.length()") { value(2) }
          jsonPath("$[0].scanDirectoryExclusions") { hasItems("test", "value") }
        }

      mockMvc
        .get("$route/${library.id}")
        .andExpect {
          status { isOk() }
          jsonPath("$.scanDirectoryExclusions.length()") { value(2) }
          jsonPath("$.scanDirectoryExclusions") { hasItems("test", "value") }
        }
    }

    @Test
    @WithMockCustomUser(roles = ["ADMIN"])
    fun `given library with exclusions when updating library then exclusions are updated`(
      @TempDir tmp: Path,
    ) {
      libraryRepository.update(library.copy(root = tmp.toUri().toURL(), scanDirectoryExclusions = setOf("test", "value")))

      // language=JSON
      val jsonString =
        """
        {
          "scanDirectoryExclusions": ["updated"]
        }
        """.trimIndent()

      mockMvc
        .patch("$route/${library.id}") {
          contentType = MediaType.APPLICATION_JSON
          content = jsonString
        }.andExpect {
          status { isNoContent() }
        }

      mockMvc
        .get("$route/${library.id}")
        .andExpect {
          status { isOk() }
          jsonPath("$.scanDirectoryExclusions.length()") { value(1) }
          jsonPath("$.scanDirectoryExclusions") { hasItems("updated") }
        }
    }
  }

  @Nested
  inner class Encryption {
    @Test
    @WithMockCustomUser(roles = ["ADMIN"])
    fun `given no encryption key when enabling encryption then return bad request and library is not changed`(
      @TempDir root: Path,
    ) {
      val existing = makeLibrary("encrypted", url = root.toUri().toURL(), id = "2")
      libraryRepository.insert(existing)

      mockMvc
        .patch("$route/${existing.id}") {
          contentType = MediaType.APPLICATION_JSON
          content = """{"encryptBooks": true}"""
        }.andExpect { status { isBadRequest() } }

      assertThat(libraryRepository.findById(existing.id).encryptBooks).isFalse
      assertThat(root.listDirectoryEntries()).isEmpty()
    }

    @Test
    @WithMockCustomUser(roles = ["ADMIN"])
    fun `given library with encryption enabled when decrypting books then return bad request`() {
      libraryRepository.insert(makeLibrary("encrypted", id = "2").copy(encryptBooks = true))

      mockMvc.post("$route/2/decrypt-books").andExpect { status { isBadRequest() } }
      mockMvc.post("$route/1/decrypt-books").andExpect { status { isAccepted() } }
      mockMvc.post("$route/3/decrypt-books").andExpect { status { isNotFound() } }
    }

    @Test
    @WithMockCustomUser
    fun `given user without ADMIN role when decrypting books then return forbidden`() {
      mockMvc.post("$route/1/decrypt-books").andExpect { status { isForbidden() } }
    }
  }

  @Nested
  inner class Upload {
    private fun upload(
      vararg parameters: Pair<String, String>,
      libraryId: String = "2",
    ) = mockMvc.post("$route/$libraryId/books") {
      parameters.forEach { (name, value) -> param(name, value) }
      contentType = MediaType.APPLICATION_OCTET_STREAM
      content = ClassPathResource("archives/zip.zip").contentAsByteArray
    }

    @Test
    @WithMockCustomUser(roles = ["ADMIN"])
    fun `given admin user when uploading books then they are written and errors are returned`(
      @TempDir root: Path,
    ) {
      libraryRepository.insert(makeLibrary(url = root.toUri().toURL(), id = "2"))

      upload("folder" to "Series: é", "fileName" to "book.cbz").andExpect { status { isAccepted() } }
      assertThat(root.resolve("Series: é").listDirectoryEntries().map { it.name }).containsExactly("book.cbz")

      upload("folder" to "Series: é", "fileName" to "book.cbz").andExpect {
        status {
          isConflict()
          reason("ERR_1021")
        }
      }
      upload("folder" to "..", "fileName" to "book.cbz").andExpect {
        status {
          isBadRequest()
          reason("ERR_1044")
        }
      }
      upload("fileName" to "book.cbz").andExpect { status { isBadRequest() } }
      upload("folder" to "a", "seriesId" to "b", "fileName" to "book.cbz").andExpect { status { isBadRequest() } }
      upload("seriesId" to "unknown", "fileName" to "book.cbz").andExpect { status { isNotFound() } }
      upload("folder" to "a", "fileName" to "book.cbz", libraryId = "unknown").andExpect { status { isNotFound() } }
      assertThat(root.listDirectoryEntries()).hasSize(1)
    }

    @Test
    @WithMockCustomUser
    fun `given user without ADMIN role when uploading then return forbidden`() {
      upload("folder" to "Series", "fileName" to "book.cbz", libraryId = library.id).andExpect { status { isForbidden() } }
    }
  }
}
