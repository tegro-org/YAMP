package org.tegro.yamp.presentation.main

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import org.tegro.yamp.data.download.TrackMarks
import javax.inject.Inject

/** The in-memory sets the track rows mark from (the downloaded badge, the offline grey): see [TrackMarks]. */
@HiltViewModel
class TrackMarksViewModel @Inject constructor(val marks: TrackMarks) : ViewModel()
