package jenavi.v1

import java.text.Normalizer
import java.util.Locale

internal fun normalizeSearchText(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
