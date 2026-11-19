package fr.codafine.suisuinian

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import java.io.File

/**
 * Finds the real file behind a location written in a reply. Claude doesn't always write the full path:
 * `category_menu.html:43` or `news/standalone/post.html:12` must still open the right file.
 * Order: the path from the repo root → next to the thread's file → any project file whose path ends
 * with it (the one closest to the thread's file wins).
 */
class PathResolver(private val project: Project) {
    private val cache = mutableMapOf<String, String?>()

    fun resolve(written: String, threadFile: String?): String? = cache.getOrPut("$written|$threadFile") { find(written, threadFile) }

    private fun find(written: String, threadFile: String?): String? {
        val base = project.basePath ?: return null
        val path = written.removePrefix("./").removePrefix("/")
        if (File(base, path).isFile) return path
        threadFile?.let { File(it).parent }?.let { dir -> if (File(base, "$dir/$path").isFile) return "$dir/$path" }
        if (DumbService.isDumb(project)) return null
        val name = path.substringAfterLast('/')
        val candidates = runCatching {
            ReadAction.compute<List<String>, Throwable> {
                FilenameIndex.getVirtualFilesByName(name, GlobalSearchScope.projectScope(project))
                    .map { relativePath(project, it) }
            }
        }.getOrDefault(emptyList()).filter { it == path || it.endsWith("/$path") }
        if (candidates.size <= 1) return candidates.firstOrNull()
        val near = threadFile ?: return candidates.minByOrNull { it.length }
        return candidates.maxByOrNull { c -> c.zip(near).takeWhile { (a, b) -> a == b }.size }
    }
}
