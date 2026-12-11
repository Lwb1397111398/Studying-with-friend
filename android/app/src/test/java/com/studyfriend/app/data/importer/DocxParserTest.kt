package com.studyfriend.app.data.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Word (.docx) 解析单测 */
class DocxParserTest {

    private fun buildDocx(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun parse_extractsCorePropsChineseHeadingStylesTablesAndFootnotes() {
        val coreXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties"
                               xmlns:dc="http://purl.org/dc/elements/1.1/">
              <dc:title>司法解释精解</dc:title>
              <dc:creator>最高法研究室</dc:creator>
            </cp:coreProperties>
        """.trimIndent()

        val stylesXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:style w:type="paragraph" w:styleId="CustomH1">
                <w:name w:val="标题 1"/>
              </w:style>
            </w:styles>
        """.trimIndent()

        val footnotesXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:footnotes xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:footnote w:id="1">
                <w:p><w:r><w:t>见2023年会议纪要第5条。</w:t></w:r></w:p>
              </w:footnote>
            </w:footnotes>
        """.trimIndent()

        val docXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p>
                  <w:pPr><w:pStyle w:val="CustomH1"/></w:pPr>
                  <w:r><w:t>第一部分 适用范围</w:t></w:r>
                </w:p>
                <w:p>
                  <w:r><w:t>本解释适用于民间借贷纠纷</w:t></w:r>
                  <w:r><w:footnoteReference w:id="1"/></w:r>
                </w:p>
                <w:tbl>
                  <w:tr>
                    <w:tc><w:p><w:r><w:t>情形</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>法律后果</w:t></w:r></w:p></w:tc>
                  </w:tr>
                  <w:tr>
                    <w:tc><w:p><w:r><w:t>套取金融机构贷款转贷</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>合同无效</w:t></w:r></w:p></w:tc>
                  </w:tr>
                </w:tbl>
                <w:p>
                  <w:pPr><w:outlineLvl w:val="0"/></w:pPr>
                  <w:r><w:t>第二部分 利率上限</w:t></w:r>
                </w:p>
                <w:p>
                  <w:r><w:t>以一年期贷款市场报价利率四倍为限。</w:t></w:r>
                </w:p>
              </w:body>
            </w:document>
        """.trimIndent()

        val bytes = buildDocx(
            mapOf(
                "docProps/core.xml" to coreXml,
                "word/styles.xml" to stylesXml,
                "word/footnotes.xml" to footnotesXml,
                "word/document.xml" to docXml,
            ),
        )
        val parsed = DocxParser.parse(bytes, "备用名称")
        assertEquals("司法解释精解", parsed.title)
        assertEquals("最高法研究室", parsed.author)
        assertEquals(2, parsed.chapters.size)
        assertEquals("第一部分 适用范围", parsed.chapters[0].title)
        val ch0Text = parsed.chapters[0].paras.joinToString("\n") { it.text }
        assertTrue(ch0Text.contains("民间借贷纠纷"))
        assertTrue(ch0Text.contains("2023年会议纪要第5条"))
        assertTrue(ch0Text.contains("套取金融机构贷款转贷"))
        assertEquals("第二部分 利率上限", parsed.chapters[1].title)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parse_rejectsNonDocxArchiveCleanly() {
        val bad = buildDocx(mapOf("hello.txt" to "not a docx"))
        DocxParser.parse(bad, "bad")
    }
}
