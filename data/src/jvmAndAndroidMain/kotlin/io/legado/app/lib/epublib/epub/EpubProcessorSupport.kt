package io.legado.app.lib.epublib.epub

import io.legado.app.constant.AppLog
import io.legado.app.lib.epublib.Constants
import org.xmlpull.v1.XmlPullParserFactory
import org.xmlpull.v1.XmlSerializer
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.UnsupportedEncodingException
import java.io.Writer

/**
 * Various low-level support methods for reading/writing epubs.
 * 
 * @author paul.siegmann
 */
class EpubProcessorSupport {

    companion object {
        @Throws(UnsupportedEncodingException::class)
        fun createXmlSerializer(out: OutputStream?): XmlSerializer? {
            return Companion.createXmlSerializer(
                OutputStreamWriter(out, Constants.CHARACTER_ENCODING)
            )
        }

        fun createXmlSerializer(out: Writer?): XmlSerializer? {
            var result: XmlSerializer? = null
            try {
                /*
             * Disable XmlPullParserFactory here before it doesn't work when
             * building native image using GraalVM
             */
                val factory: XmlPullParserFactory = XmlPullParserFactory.newInstance()
                factory.setValidating(true)
                result = factory.newSerializer()

                //result = new KXmlSerializer();
                result.setFeature(
                    "http://xmlpull.org/v1/doc/features.html#indent-output", true
                )
                result.setOutput(out)
            } catch (e: Exception) {
                AppLog.put(
                    "When creating XmlSerializer: " + e.javaClass.getName() + ": " + e
                        .message
                )
            }
            return result
        }
    }
}
