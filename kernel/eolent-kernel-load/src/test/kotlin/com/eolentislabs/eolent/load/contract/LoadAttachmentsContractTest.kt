package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.loading.LoadErasure
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadFailedException
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadPlanRequest
import com.eolentislabs.eolent.load.LoadRefusedException
import com.eolentislabs.eolent.load.LoadRunnerFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** The old files of hub `spec/load.md` section 11.2 (LT10). */
@Suppress("FunctionNaming")
class LoadAttachmentsContractTest : LoadHarness() {
    private val mapping =
        MAPPING.trimEnd().removeSuffix("}") +
            """
            , "files": [
              { "entity": "Sales.Invoice", "table": "bills", "from": "scans", "record": ["bill"], "path": "file",
                "name": "title", "folder": "old-files" } ] }
            """

    private fun scan(
        bill: Int,
        file: String?,
        title: String? = null,
    ): Map<String, Any?> = mapOf("bill" to bill, "file" to file, "title" to title)

    private fun put(
        path: String,
        text: String = "%PDF-1.7\nan invented scan",
    ): Path {
        val file = folder.resolve(path)
        Files.createDirectories(file.parent)
        return Files.writeString(file, text)
    }

    private fun writeData() {
        writeSample()
        put("old-files/2024/a.pdf")
        put("outside.pdf")
        put("old-files/b.exe", "MZ")
        put("old-files/c.pdf", "not a pdf")
        Files.createSymbolicLink(folder.resolve("old-files/link.pdf"), folder.resolve("outside.pdf"))
        write(
            "scans",
            listOf(
                scan(1, "2024/a.pdf", "Contract 1.pdf"),
                scan(1, "2024\\a.pdf"),
                scan(2, "gone.pdf"),
                scan(3, "../outside.pdf"),
                scan(4, "b.exe"),
                scan(5, "c.pdf"),
                scan(6, "link.pdf"),
                scan(7, null),
                scan(999, "2024/a.pdf"),
            ),
        )
    }

    private fun names(host: Host): List<String> = host.column("select name from eolent_files order by name", String::class.java)

    private fun fileRows(host: Host): Int =
        host.column("select count(*) from eolent_load_map where entity = 'file:Sales.Invoice'", Int::class.java).single()

    @Test
    fun `files are added once with the rules of the files module`() {
        writeData()
        val host = host()

        val result = run(host, mapping = mapping)

        val files = result.files.single()
        assertThat(listOf(files.read, files.added, files.unchanged, files.noFile, files.notLoaded, files.missing, files.refused))
            .containsExactly(9, 1, 1, 1, 1, 1, 4)
        assertThat(result.listed.filter { it.code == "missing-file" }.map { it.legacyId }).containsExactly("oldshop:bills:2")
        assertThat(result.listed.filter { it.code == "refused-file" }.map { it.legacyId })
            .containsExactlyInAnyOrder("oldshop:bills:3", "oldshop:bills:4", "oldshop:bills:5", "oldshop:bills:6")
        // The two spellings of one path are one file.
        assertThat(names(host)).containsExactly("Contract 1.pdf")
        // No entry and no event of their own: the load entry counts them.
        assertThat(host.events().map { it.get("data") }.mapNotNull { it.get("action")?.asString() }).containsOnly("load")
        assertThat(host.counted("Files.StoredFile")).isEqualTo(1)

        // A file that a person removed since is not added again.
        host.execute("delete from eolent_files")
        val again = run(host, mapping = mapping).files.single()

        assertThat(listOf(again.added, again.unchanged)).containsExactly(0, 2)
        assertThat(names(host)).isEmpty()

        put("old-files/2024/a.pdf", "%PDF-1.7\nanother scan")
        assertThat(run(host, mapping = mapping).files.single().added).isEqualTo(1)
        assertThat(host.counted("Files.StoredFile")).isEqualTo(2)
    }

    @Test
    fun `a plan counts the files that are missing or outside the folder`() {
        writeData()
        val host = host()

        val plan =
            host.context
                .getBean(LoadRunnerFactory::class.java)
                .runner()
                .plan(
                    LoadPlanRequest(LoadMapping.parse(mapping), FolderLoadSource(folder), TENANT_A, mappingFolder = folder),
                )

        assertThat(plan.problems).isEmpty()
        val files = plan.files.single()
        assertThat(listOf(files.read, files.missing, files.outside)).containsExactly(8, 1, 2)
        assertThat(host.events()).isEmpty()
    }

    @Test
    fun `a program without the files module is refused before anything is written`() {
        writeData()
        val files = "com.eolentislabs.eolent.files.api."
        val without = "${files}FilesAutoConfiguration,${files}FilesPublicImagesAutoConfiguration"
        val host = host(properties = mapOf("spring.autoconfigure.exclude" to without))

        assertThatThrownBy { run(host, mapping = mapping) }
            .isInstanceOf(LoadRefusedException::class.java)
            .hasMessageContaining("files module")
        assertThat(host.customers()).isEmpty()
    }

    @Test
    fun `the rows of the files go with an erased record and its files do not come back`() {
        writeData()
        val host = host()
        run(host, mapping = mapping)
        assertThat(fileRows(host)).isEqualTo(1)
        val erased = KEY.idOf(TENANT_A, "Sales.Invoice", "oldshop:bills:1")

        host.read { host.context.getBean(LoadErasure::class.java).forget("Sales.Invoice", erased) }

        assertThat(fileRows(host)).isZero()
        val again = run(host, mapping = mapping).files.single()
        assertThat(listOf(again.added, again.erased)).containsExactly(0, 2)
    }

    @Test
    fun `a file whose commit lost its answer is not added twice`() {
        writeData()
        val host = host(extra = listOf(LosingCommits::class.java))
        run(host)
        LostAnswer.lost.set(0)
        LostAnswer.armed.set(true)

        assertThatThrownBy { run(host, mapping = mapping) }.isInstanceOf(LoadFailedException::class.java)
        assertThat(LostAnswer.lost.get()).isEqualTo(1)
        val again = run(host, mapping = mapping).files.single()

        assertThat(listOf(again.added, again.unchanged)).containsExactly(0, 2)
        assertThat(names(host)).containsExactly("Contract 1.pdf")
    }
}
