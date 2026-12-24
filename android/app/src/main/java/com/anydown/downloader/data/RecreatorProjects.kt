package com.anydown.downloader.data

import android.content.Context
import com.anydown.downloader.domain.recreator.RecreatorFilterBuilder
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import org.json.JSONObject
import java.io.File

/**
 * Recreate projects on disk: the plan, the videos it needs, and rendered shots.
 *
 * Videos are copied in because a picked file can only be read while Android
 * lets us, and ffmpeg needs a real path. That makes projects big, so the list
 * shows what each one takes up, and only the open one keeps its rendered shots.
 *
 * Originals are kept apart from the projects, because several references cut
 * from the same originals share one copy. It goes when the last project using
 * it does.
 *
 * They live outside the cache folder, which Android empties when it likes, and
 * outside cloud backup, which they would fill.
 */
object RecreatorProjects {

    private const val FILE = "project.json"
    private const val SEGMENTS = "segments"

    data class Project(
        val id: String,
        val name: String,
        val plan: EditPlan,
        /** The last render, if it's still where it was saved. */
        val outputPath: String?,
        /** False when the plan has been edited since that render. */
        val outputIsCurrent: Boolean,
    )

    data class Summary(
        val id: String,
        val name: String,
        val shots: Int,
        /** What deleting it would free. */
        val bytes: Long,
        /** Originals that other projects use as well. */
        val sharedBytes: Long,
        val updatedAt: Long,
    )

    private fun root(context: Context) = File(context.noBackupFilesDir, "recreator").apply { mkdirs() }

    private fun originalsRoot(context: Context) = File(context.noBackupFilesDir, "recreator-originals").apply { mkdirs() }

    /** Where the originals picked for one run go. */
    fun originals(context: Context, run: String) = File(originalsRoot(context), run).apply { mkdirs() }

    fun dir(context: Context, id: String) = File(root(context), id).apply { mkdirs() }
    fun inputs(context: Context, id: String) = File(dir(context, id), "inputs").apply { mkdirs() }
    fun segments(context: Context, id: String) = File(dir(context, id), SEGMENTS).apply { mkdirs() }
    fun verifyGrid(context: Context, id: String) = File(dir(context, id), "verify_grid.png")

    /** Leaves [name] or [outputPath] as they were when null. */
    @Synchronized
    fun save(context: Context, id: String, plan: EditPlan, name: String? = null, outputPath: String? = null) {
        // Not dir(): saving late must not bring a deleted project back.
        val folder = File(root(context), id)
        if (!folder.isDirectory) return
        val file = File(folder, FILE)
        val old = if (file.isFile) runCatching { JSONObject(file.readText()) }.getOrNull() else null
        val planJson = plan.toJson()
        val rendered = if (outputPath != null) digest(planJson) else old?.optString("rendered").orEmpty()
        val json = JSONObject()
            .put("version", 1)
            .put("rendered", rendered)
            .put("name", name ?: old?.optString("name").orEmpty().ifBlank { "Untitled" })
            .put("output_path", outputPath ?: old?.optString("output_path").orEmpty())
            .put("plan", planJson)
        // Written aside first, so being killed midway can't damage the good copy.
        val part = File(folder, "$FILE.part")
        part.writeText(json.toString())
        if (!part.renameTo(file)) part.delete()
    }

    private fun digest(plan: JSONObject) = RecreatorFilterBuilder.fingerprint(listOf(listOf(plan.toString())))

    /** Null if it's gone, damaged, or missing one of its videos. */
    @Synchronized
    fun load(context: Context, id: String): Project? = runCatching {
        val json = JSONObject(File(File(root(context), id), FILE).readText())
        val plan = EditPlan.fromJson(json.getJSONObject("plan"))
        val inputsExist = (plan.sources.map { it.path } + plan.refPath).all { File(it).isFile }
        if (!inputsExist || plan.shots.isEmpty()) null
        else Project(
            id = id,
            name = json.optString("name"),
            plan = plan,
            outputPath = json.optString("output_path").takeIf { it.isNotBlank() && File(it).isFile },
            outputIsCurrent = json.optString("rendered") == digest(plan.toJson()),
        )
    }.getOrNull()

    /** How many projects use each folder of originals. */
    private fun originalsInUse(context: Context): Map<File, Int> =
        root(context).listFiles().orEmpty().flatMap { folder ->
            runCatching {
                EditPlan.fromJson(JSONObject(File(folder, FILE).readText()).getJSONObject("plan"))
                    .sources.mapNotNull { File(it.path).parentFile }.distinct()
            }.getOrDefault(emptyList())
        }.groupingBy { it }.eachCount()

    private fun dropUnusedOriginals(context: Context) {
        val inUse = originalsInUse(context)
        originalsRoot(context).listFiles().orEmpty().filter { it !in inUse }.forEach { it.deleteRecursively() }
    }

    private fun File.totalBytes() = walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Newest first. */
    fun list(context: Context): List<Summary> {
        val inUse = originalsInUse(context)
        val originalsRoot = originalsRoot(context)
        return root(context).listFiles().orEmpty().mapNotNull { folder ->
            val file = File(folder, FILE)
            val project = load(context, folder.name) ?: return@mapNotNull null
            val (shared, own) = project.plan.sources.mapNotNull { File(it.path).parentFile }.distinct()
                .filter { it.parentFile == originalsRoot }
                .partition { (inUse[it] ?: 0) > 1 }
            Summary(
                id = project.id,
                name = project.name,
                shots = project.plan.shots.size,
                bytes = folder.totalBytes() + own.sumOf { it.totalBytes() },
                sharedBytes = shared.sumOf { it.totalBytes() },
                updatedAt = file.lastModified(),
            )
        }.sortedByDescending { it.updatedAt }
    }

    /** Not while a run is going: its originals belong to no project until the first is matched. */
    @Synchronized
    fun delete(context: Context, id: String) {
        // Ids come from this app, but a blank one would mean every project.
        if (id.isBlank()) return
        File(root(context), id).deleteRecursively()
        dropUnusedOriginals(context)
    }

    fun dropSegments(context: Context, id: String) {
        File(File(root(context), id), SEGMENTS).deleteRecursively()
    }

    /**
     * Clears what nothing can use any more: rendered shots, runs that never got as
     * far as a plan, originals no project uses, and the cache folder that versions
     * before 1.12 left full copies of every video in. For before a run starts.
     */
    @Synchronized
    fun cleanUp(context: Context) {
        File(context.cacheDir, "recreator").deleteRecursively()
        root(context).listFiles().orEmpty().forEach { folder ->
            if (File(folder, FILE).isFile) dropSegments(context, folder.name) else folder.deleteRecursively()
        }
        dropUnusedOriginals(context)
    }
}
