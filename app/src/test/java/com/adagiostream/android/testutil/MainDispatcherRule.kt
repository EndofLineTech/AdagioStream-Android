package com.adagiostream.android.testutil

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule : TestWatcher() {
    val dispatcher = UnconfinedTestDispatcher()

    private val viewModels = mutableListOf<ViewModel>()

    /**
     * Registers [viewModel] so its viewModelScope is cancelled and JOINED
     * before Dispatchers.Main is reset (beads_adagio-c9u). Without this, a
     * coroutine still inside withContext(Dispatchers.IO) when the test ends
     * (e.g. an un-awaited request failing after @After closed the
     * MockWebServer) resumes onto a reset Main, throws, and runTest blames
     * the NEXT test with UncaughtExceptionsBeforeTest.
     */
    fun <T : ViewModel> track(viewModel: T, vararg moreJobs: Job): T = viewModel.also {
        viewModels += it
        jobs += moreJobs
    }

    /** Jobs that outlive their ViewModel on purpose (an edit that must finish after Back); cancelled the same way. */
    private val jobs = mutableListOf<Job>()

    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
    }

    override fun finished(description: Description) {
        try {
            // Runs after @After, so the server is already closed and blocking
            // calls fail fast; the join just waits for those resumes to land
            // while Main is still the test dispatcher.
            runBlocking {
                withTimeout(10.seconds) {
                    viewModels.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
                    jobs.forEach { it.cancelAndJoin() }
                }
            }
        } finally {
            viewModels.clear()
            jobs.clear()
            Dispatchers.resetMain()
        }
    }
}
