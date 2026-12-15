package com.adagiostream.android.testutil

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * beads_adagio-c9u: a viewModelScope coroutine still inside
 * withContext(Dispatchers.IO) when a test ends (e.g. an un-awaited request
 * failing after @After closed the MockWebServer) resumed onto Dispatchers.Main
 * AFTER the rule's resetMain(), threw "Dispatchers.Main was accessed when the
 * platform dispatcher was absent", and runTest blamed the NEXT test with
 * UncaughtExceptionsBeforeTest.
 */
class MainDispatcherRuleTest {

    @Test
    fun `viewModel IO work in flight at teardown does not leak into the next test`() {
        runTest { } // arm the coroutines-test uncaught-exception collector

        val rule = MainDispatcherRule()
        val body = object : Statement() {
            override fun evaluate() {
                val vm = rule.track(object : ViewModel() {})
                // Like a blocking OkHttp call: not cancellable, finishes after the test body.
                vm.viewModelScope.launch { withContext(Dispatchers.IO) { Thread.sleep(200) } }
            }
        }
        rule.apply(body, Description.EMPTY).evaluate()
        Thread.sleep(500) // let any straggler resume

        runTest { } // throws UncaughtExceptionsBeforeTest if the resume leaked
    }
}
