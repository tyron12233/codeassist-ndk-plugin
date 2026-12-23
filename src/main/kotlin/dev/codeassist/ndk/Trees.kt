package dev.codeassist.ndk

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.stream.Collectors

/**
 * Delete [dir] and what is in it. A symbolic link is deleted as a link: `File.deleteRecursively` goes through one
 * and empties whatever folder it points at.
 */
internal fun deleteTree(dir: Path) {
    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
    Files.walk(dir).use { walk -> walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList()) }
        .forEach { runCatching { Files.deleteIfExists(it) } }
}
