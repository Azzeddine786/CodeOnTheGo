package dev.warsha.engine.build

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

enum class TestStatus { PASSED, FAILED, SKIPPED }

data class TestCase(val className: String, val name: String, val status: TestStatus, val seconds: Double, val failure: String?)

data class TestReport(val cases: List<TestCase>, val unreadable: List<String>) {
	fun count(s: TestStatus) = cases.count { it.status == s }

	/** No tests is not a pass, and neither is a report that could not be read. */
	val passed get() = cases.isNotEmpty() && unreadable.isEmpty() && count(TestStatus.FAILED) == 0
}

/** Reads the JUnit XML files Gradle writes for every test class. */
object TestResults {
	fun read(dir: File): TestReport {
		val bad = ArrayList<String>()
		val cases = dir.listFiles { f -> f.name.startsWith("TEST-") && f.extension == "xml" }.orEmpty().sortedBy { it.name }.flatMap { f ->
			try {
				parse(f)
			} catch (e: Exception) {
				bad.add(f.name)
				emptyList()
			}
		}
		return TestReport(cases, bad)
	}

	private fun parse(f: File): List<TestCase> {
		val factory = DocumentBuilderFactory.newInstance().apply {
			isExpandEntityReferences = false
			// Android's parser does not know this feature; it does not resolve external entities anyway.
			runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
		}
		val nodes = factory.newDocumentBuilder().parse(f).getElementsByTagName("testcase")
		return (0 until nodes.length).map { i ->
			val e = nodes.item(i) as Element
			val failure = (first(e, "failure") ?: first(e, "error"))?.let { it.textContent.trim().ifEmpty { it.getAttribute("message") } }
			TestCase(
				e.getAttribute("classname"), e.getAttribute("name"),
				if (failure != null) TestStatus.FAILED else if (first(e, "skipped") != null) TestStatus.SKIPPED else TestStatus.PASSED,
				e.getAttribute("time").toDoubleOrNull() ?: 0.0, failure,
			)
		}
	}

	private fun first(e: Element, tag: String) = e.getElementsByTagName(tag).item(0) as Element?
}
