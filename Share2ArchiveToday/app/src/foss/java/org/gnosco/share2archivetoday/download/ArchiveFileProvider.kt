package org.gnosco.share2archivetoday.download

import androidx.core.content.FileProvider
import org.gnosco.share2archivetoday.R

/** Grants read access to archive metadata files in app-private storage. */
class ArchiveFileProvider : FileProvider(R.xml.archive_file_paths)
