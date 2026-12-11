/**
 * The file layer a library's files are kept through ({@link org.researchzosho.files.Layer}), and the encrypting file system under it
 * ({@link org.researchzosho.files.Seal}, {@link org.researchzosho.files.SealedProvider}, {@link org.researchzosho.files.SealedChannel}),
 * which the program turns on for a library when its person's setting encryption or its account service's accounts_encryption says so.
 *
 * <h2>What an encrypted library protects, and what it does not</h2>
 *
 * <p>It protects a library's files against someone who has the disk, or a copy of it (a backup, a lost laptop, a folder copied
 * somewhere), and not the key: they cannot read any file's contents, any file or folder name, or where a link points within the library
 * (the names of a target inside it are sealed as names are; a target outside it is kept as written, and an absolute target keeps the
 * root's own path in clear). It does not protect against a program running as the person while the library is open: that program can
 * ask the library, or read the key from memory.
 *
 * <p>Someone with the disk can still see:
 * <ul>
 *   <li>every file's exact size;</li>
 *   <li>the shape of the tree: how many folders and files there are, and which file is in which folder;</li>
 *   <li>how long each name is, to within a byte, and which names are the same (one name is written the same way everywhere in a library);</li>
 *   <li>when each file was made, changed and last read, as the system keeps those times;</li>
 *   <li>that an entry is a link, and how many folders up or down it goes;</li>
 *   <li>by comparing two copies of the disk taken at different times, which 4 KiB parts of a file were written in between, and how often a
 *   file is written.</li>
 * </ul>
 *
 * <p>The library notices, and says that the file was changed instead of giving wrong contents, when someone without the key:
 * <ul>
 *   <li>changes any byte of a file's contents, of its header, or of a name, when the part is next read by a process that does not hold
 *   it in memory (a process that read that part before keeps answering the bytes it read, which are the library's own, until the part
 *   leaves its memory);</li>
 *   <li>moves a part of a file to another place in it, or into another file;</li>
 *   <li>swaps the headers of two files;</li>
 *   <li>puts the record of a long name where a file's contents belong, or the other way round;</li>
 *   <li>cuts a file in the middle of one of its 4 KiB parts;</li>
 *   <li>puts in a file the library did not write and that is not empty (such a file is left out of what the library lists, and is not
 *   removed with its folder);</li>
 *   <li>gives the library the wrong key.</li>
 * </ul>
 *
 * <p>The library does NOT notice when someone with the disk:
 * <ul>
 *   <li>puts a whole file back to an older copy of itself, or one 4 KiB part of a file back to an older version of that same part;</li>
 *   <li>cuts a file exactly at the end of one of its 4 KiB parts (it then reads as a shorter file);</li>
 *   <li>removes a file or a folder, or puts back one that was removed;</li>
 *   <li>swaps the names of two files, moves a file into another folder, or copies a file of the library to another name in it;</li>
 *   <li>empties a file on disk, its header too (it then reads as an empty file), or puts an empty file or an empty folder under a name
 *   the library uses;</li>
 *   <li>points a link at other names of the library, or at a place outside it;</li>
 *   <li>puts back the old parts of a file that was written again whole, while a reader that had it open across that rewrite still reads
 *   it (that reader opens them under the old header; a reader that opens the file afresh does not);</li>
 *   <li>changes the times.</li>
 * </ul>
 *
 * <p>A name may be up to 255 bytes long in UTF-8, the most Linux takes, so that a library's names fit on every system. A longer one, or
 * one that is not whole Unicode text (an unpaired surrogate, which Windows takes and UTF-8 cannot write), is refused by the layer itself
 * before anything is written, in the system's words; a folder missing on the way is said first, as most system calls say it. macOS and
 * Windows take up to 255 characters: there a name of more than 255 bytes in fewer characters is taken by a plain folder and refused by
 * an encrypted library. A link whose target holds such a name is refused when it is made.
 *
 * <p>On Windows the layer answers as Windows does: a name too long in Windows's own words ("The filename, directory name, or volume label
 * syntax is incorrect"), and a path with a file on its way as "no such file". A clear name never reaches the disk, so an encrypted
 * library holds names a plain folder on Windows cannot: a name Windows keeps for a device such as CON or NUL, or one with a dot at its
 * end, is made, listed and opened there like any other. A listing leaves out exactly the names this system's own paths cannot be made of
 * (on Windows one of the characters {@code < > : " | ? *}, a backslash, a control character or a space at the end), which only a library
 * written on Linux or macOS holds: such an entry is said once for its folder in the program's log (how many and one name on disk, nothing
 * of a clear name) and stays whole for the system that wrote it; a folder that holds nothing else is not removed, with a sentence that
 * says why. How many entries a plain folder on this system could not hold is the layer's question for the program
 * ({@link org.researchzosho.files.Layer#notHeldPlain}), asked before a library is made plain. A copy keeps what a plain copy keeps
 * there: its source's time of last change and its read-only, hidden and system attributes, and with COPY_ATTRIBUTES its access list too.
 * A name another thread or process is removing refuses every open of it on Windows for that moment: a long name's record so refused is
 * taken as going away and looked at again after short pauses; a link to it refused for good is a record published by the rename, as on a
 * disk with no links, and any other refusal for good is said as Windows said it.
 *
 * <p>An encrypted library does not follow a link that points outside it ({@link org.researchzosho.files.LinkOutOfTheLibrary}): through
 * such a link nothing is read, written, made, listed or looked at, a look says the path is not there, and nothing of the library is
 * written beyond it. The link itself stays a link (its own attributes, its target, its removal); toRealPath alone answers, with the
 * plain real place, so a check of where a path lies says "outside". A program that opens files by a real path (Lucene's index) refuses
 * a real place outside the library ({@code Layer.outsideItsLibrary}). For stage 5's documents: a folder of a library a person linked to
 * another disk is not followed once the library is encrypted.
 *
 * <p>Two processes take turns on a file by the layer's own lock, on byte 2^62 of the file on disk, where no byte of a file lies. On Linux
 * and macOS a process lets go every lock it holds on a file when it closes any descriptor of that file; the layer closes each of its own
 * descriptors of a library's file only while no thread of the process holds the layer's lock on it, and a time or a mode set on a file
 * (the system sets them through a descriptor of its own) waits the same way, so the layer's lock is never let go in the middle of a step
 * by the layer's own calls. What remains is a descriptor the program itself opens on a library's file round the layer (its copies of a
 * library as it lies) and closes while another thread of the process writes that file: that lets the lock go, as on any POSIX system;
 * stage 3 brings those copies under the same rule. On Windows closing a descriptor lets go only that descriptor's locks.
 *
 * <p>The program's own locks on a file lie above the layer's byte, on every system: the program's lock on bytes p .. p + n of a file is
 * taken on bytes 2^62 + 1 + p .. 2^62 + 1 + p + n on disk. Between programs that lock, it is a plain file's lock: another process's lock,
 * or another channel's in the same process, on the same bytes is refused, shared and exclusive as asked. It never stops a read or a write:
 * on Windows a lock forbids every other descriptor to read or write the bytes it covers (and a shared one forbids writing them to its own
 * descriptor too), while the layer reads a file's header and its whole records through each channel's own descriptor, so a lock on the
 * file's own bytes would stop another process at its very opening of a lock file the program holds. So, unlike a plain file on Windows, a
 * file of an encrypted library that the program has locked is read and written through its other channels, as on Linux and macOS. The
 * layer opens one descriptor for each channel the program opens and closes it when the program closes the channel, so a program that
 * closes another channel of a file it has locked lets its own lock go under the layer exactly as on a plain disk of its system, and no
 * look the layer makes (a size, a listing, a long name's record) opens that file. Locks are not kept on disk: a library carried from one
 * system to another meets nothing of them.
 *
 * <p>When the computer stops in the middle of a write (the program is killed), each 4 KiB part of a file is either as it was or as it was
 * being written, as with a plain file. When the power goes off and the disk is one that can leave a 4 KiB write half done, the part being
 * written can be lost, up to 4 KiB that may include words written before; the library says so when it reads it, and the file can be cut
 * back to the parts that are whole ({@code Layer.cutTornEnd}). A plain file would have kept the earlier words.
 *
 * <p>Names are compared exactly, on every system: two names that differ only in upper and lower case, or in how an accented letter is
 * written (composed or decomposed), are two different files in an encrypted library, as on Linux, even on a Mac or on Windows where
 * plain folders treat them as one. Run across machines: a library written on Linux with names in both forms (accented Latin, Japanese
 * with a voicing mark) lists, opens and takes new names of both forms on a Mac, and the reverse; the JDK hands the layer a name's text
 * as the program gave it, and the disk names are the same bytes on both. A name that is not whole Unicode text is refused, so no two
 * names share one.
 */
package org.researchzosho.files;
