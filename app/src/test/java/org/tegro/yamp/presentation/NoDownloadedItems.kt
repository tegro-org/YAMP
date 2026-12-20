package org.tegro.yamp.presentation

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf

/** A page with no complete downloaded item: the explicit value for [org.tegro.yamp.presentation.catalog.CatalogPageScreen]'s required `downloadedItems`. */
val NoDownloadedItems: State<Set<String>> = mutableStateOf(emptySet())
