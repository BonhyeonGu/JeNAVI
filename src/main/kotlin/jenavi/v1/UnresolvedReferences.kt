package jenavi.v1

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.server.ResponseStatusException

data class UnresolvedReference(val field: String, val value: String, val suggestions: List<String>)

class UnresolvedReferencesException(val unresolved: List<UnresolvedReference>) : ResponseStatusException(
    HttpStatus.NOT_FOUND,
    unresolved.joinToString(prefix = "Unresolved reference: ") { "${it.field} = ${it.value}" }
)

internal class EmptyMatchException(val result: Any, reasonText: String, status: HttpStatus = HttpStatus.NOT_FOUND) :
    ResponseStatusException(status, reasonText)

@RestControllerAdvice(basePackages = ["jenavi.v1", "jenavi.spatial"])
class UnresolvedReferenceAdvice {
    @ExceptionHandler(UnresolvedReferencesException::class)
    fun unresolved(error: UnresolvedReferencesException): ResponseEntity<Map<String, String?>> =
        ResponseEntity.status(error.statusCode).body(mapOf("message" to error.reason))
}

internal fun closestCanonicalValues(
    value: String,
    candidates: Iterable<String>,
    names: Map<String, Iterable<String>>? = null,
): List<String> {
    val input = normalizeReference(value)
    val inputName = normalizeSearchText(value)
    return candidates.asSequence().distinct().map { candidate ->
        val normalized = normalizeReference(candidate)
        val rank = if (names == null) {
            val contains = input.isNotEmpty() && normalized.isNotEmpty() &&
                (normalized.contains(input) || input.contains(normalized))
            if (contains) 0 else 1
        } else {
            names[candidate]?.minOfOrNull { name ->
                val normalizedName = normalizeSearchText(name)
                when {
                    inputName.isNotEmpty() && normalizedName == inputName -> 0
                    inputName.isNotEmpty() && inputName in normalizedName -> 1
                    else -> 2
                }
            } ?: 2
        }
        Triple(candidate, rank, editDistance(input, normalized))
    }.sortedWith(compareBy<Triple<String, Int, Int>> { it.second }
        .thenBy { it.third }.thenBy { it.first })
        .take(3).map { it.first }.toList()
}

private fun normalizeReference(value: String) = value.lowercase().filter(Char::isLetterOrDigit)

internal fun editDistance(left: String, right: String): Int {
    val previous = IntArray(right.length + 1) { it }
    for ((leftIndex, leftChar) in left.withIndex()) {
        var diagonal = previous[0]
        previous[0] = leftIndex + 1
        for ((rightIndex, rightChar) in right.withIndex()) {
            val above = previous[rightIndex + 1]
            val substitution = diagonal + if (leftChar == rightChar) 0 else 1
            previous[rightIndex + 1] = minOf(previous[rightIndex] + 1, above + 1, substitution)
            diagonal = above
        }
    }
    return previous.last()
}
