package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.localization.ModuleMessages
import com.eolentislabs.eolent.kernel.localization.ResourceFile
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import org.springframework.core.io.Resource
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.core.io.support.ResourcePatternResolver

/** The modules found on the classpath: their manifests and their messages. */
public class DiscoveredModules(
    manifests: List<ModuleManifest>,
    messages: List<ModuleMessages>,
) {
    public val manifests: List<ModuleManifest> = manifests.toList()
    public val messages: List<ModuleMessages> = messages.toList()
}

/**
 * Finds the modules of an application on the classpath. A module's jar carries its manifest at
 * `META-INF/eolent/modules/<name>/module.json`; the resource files its `localization.resources` lists are read relative to
 * the manifest, so the paths of the hub's examples (`i18n/en.json`) work as they are.
 */
public object ModuleDiscovery {
    /** Where module manifests are found. */
    public const val PATTERN: String = "classpath*:META-INF/eolent/modules/*/module.json"

    /**
     * Reads every manifest on the classpath of [resolver] and the resource files each one lists, checking them as they are
     * read (hub `spec/localization.md` section 4). The module set is checked as a whole later, by
     * [com.eolentislabs.eolent.kernel.modules.ModuleSet.of].
     */
    public fun discover(resolver: ResourcePatternResolver = PathMatchingResourcePatternResolver()): DiscoveredModules {
        val found = resolver.getResources(PATTERN).sortedBy { it.description }
        val manifests = mutableListOf<ModuleManifest>()
        val messages = mutableListOf<ModuleMessages>()
        for (resource in found) {
            val source = resource.description
            val manifest = resource.inputStream.use { ManifestReader.read(it, source) }
            manifests += manifest
            val files =
                manifest.localization?.resources.orEmpty().map { path ->
                    val file = resource.createRelative(path)
                    check(file.exists()) { "$source lists the resource file $path, which is not there" }
                    read(file, path)
                }
            if (manifest.localization != null || files.isNotEmpty() || manifest.errors.isNotEmpty()) {
                messages += ModuleMessages.of(manifest, files)
            }
        }
        return DiscoveredModules(manifests, messages)
    }

    private fun read(
        file: Resource,
        path: String,
    ): ResourceFile = file.inputStream.use { ResourceFile.read(it, ResourceFile.cultureOf(path), file.description) }
}
