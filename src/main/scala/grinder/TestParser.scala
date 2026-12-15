package grinder;

import java.io.File

class TestXmlParser {

  def parseFile(file: File): List[TestCase] = {
    val sourceXml = XmlUtils.loadXmlFromFile(file)

    val testCases = sourceXml \\ "test"

    testCases.map(test => {
      val title = (test \ "test-title").text
      val href = (test \ "test-href").text
      val refValue = (test \ "reference-value").text
      val refHref = (test \ "reference-href").text
      val flagTitle = (test \ "flag-title").text
      val flags = (test \ "flags" \\ "flag").map(_.text).toSeq

      TestCase(title, href: String, refValue, refHref, flagTitle, flags)
    }).toList
  }

  def parserTests: List[TestCase] = {
    val file = new File(s"${grinder.Boot.UserDir}/data/test-cases.xml")
    parseFile(file)
  }

}
