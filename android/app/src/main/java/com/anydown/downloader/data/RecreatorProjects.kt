package com.anydown.downloader.data

import android.content.Context
import com.anydown.downloader.domain.recreator.RecreatorFilterBuilder
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import org.json.JSONObject
import java.io.File
import java.io.IOException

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
        /** It can't be opened, only deleted: its file can't be read, or a video of its is gone. */
        val isDamaged: Boolean = false,
    )

    private fun root(context: Context) = File(context.noBackupFilesDir, "recreator").apply { mkdirs() }

    private fun originalsRoot(context: Context) = File(context.noBackupFilesDir, "recreator-originals").apply { mkdirs() }

    /** Where the originals picked for one run go. */
    fun originals(context: Context, run: String) = File(originalsRoot(context), run).apply { mkdirs() }

    fun dir(context: Context, id: String) = File(root(context), id).apply { mkdirs() }
    fun inputs(context: Context, id: String) = File(dir(context, id), "inputs").apply { mkdirs() }
    fun segments(context: Context, id: String) = File(dir(context, id), SEGMENTS).apply { mkdirs() }
    /** The first page. Long videos have more, see [gridPages]. */
    fun verifyGrid(context: Context, id: String) = File(dir(context, id), "verify_grid.png")
    fun gridPage(first: File, number: Int) = if (number == 1) first else File(first.parentFile, "verify_grid_$number.png")

    /** Those there are, starting from [first]. */
    fun gridPages(first: File): List<File> =
        generateSequence(1) { it + 1 }.map { gridPage(first, it) }.takeWhile { it.isFile }.toList()

    /** Leaves [name] or [outputPath] as they were when null. Throws if it can't be written. */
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
        try {
            part.writeText(json.toString())
            if (!part.renameTo(file)) throw IOException("Couldn't replace $file")
        } catch (e: IOException) {
            part.delete()
            throw e
        }
    }

    fun name(context: Context, id: String): String = runCatching {
        JSONObject(File(File(root(context), id), FILE).readText()).getString("name")
    }.getOrNull().orEmpty().ifBlank { "Untitled" }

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

    /** The folders of originals a project uses, or null if its file can't be read. */
    private fun originalsOf(folder: File): List<File>? = runCatching {
        EditPlan.fromJson(JSONObject(File(folder, FILE).readText()).getJSONObject("plan"))
            .sources.mapNotNull { File(it.path).parentFile }.distinct()
    }.getOrNull()

    /**
     * Leaves everything alone while any project can't be read: which originals that
     * one needs isn't known. It's in the list, so it can be deleted.
     */
    private fun dropUnusedOriginals(context: Context) {
        val projects = root(context).listFiles()?.filter { File(it, FILE).exists() } ?: return
        val inUse = projects.flatMap { originalsOf(it) ?: return }.toSet()
        originalsRoot(context).listFiles().orEmpty().filter { it !in inUse }.forEach { it.deleteRecursively() }
    }

    private fun File.totalBytes() = walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Newest first. */
    fun list(context: Context): List<Summary> {
        val folders = root(context).listFiles().orEmpty().filter { File(it, FILE).exists() }
        val originals = folders.associateWith { originalsOf(it).orEmpty() }
        val inUse = originals.values.flatten().groupingBy { it }.eachCount()
        val originalsRoot = originalsRoot(context)
        return folders.map { folder ->
            val file = File(folder, FILE)
            val project = load(context, folder.name)
            val (shared, own) = originals.getValue(folder)
                .filter { it.parentFile == originalsRoot }
                .partition { (inUse[it] ?: 0) > 1 }
            Summary(
                id = folder.name,
                name = project?.name ?: "Damaged project",
                shots = project?.plan?.shots?.size ?: 0,
                bytes = folder.totalBytes() + own.sumOf { it.totalBytes() },
                sharedBytes = shared.sumOf { it.totalBytes() },
                updatedAt = file.lastModified(),
                isDamaged = project == null,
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
     * Clears what a run that was stopped or failed left behind: references that
     * never got as far as a plan, and originals no project uses. Not while a run
     * is going, as its own look just like that.
     */
    @Synchronized
    fun dropLeftovers(context: Context) {
        root(context).listFiles().orEmpty().filterNot { File(it, FILE).exists() }.forEach { it.deleteRecursively() }
        dropUnusedOriginals(context)
    }

    /**
     * [dropLeftovers], rendered shots, and the cache folder that versions before
     * 1.12 left full copies of every video in. For before a run starts.
     */
    @Synchronized
    fun cleanUp(context: Context) {
        File(context.cacheDir, "recreator").deleteRecursively()
        root(context).listFiles().orEmpty().forEach { dropSegments(context, it.name) }
        dropLeftovers(context)
    }
}
