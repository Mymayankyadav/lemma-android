package io.github.mymayankyadav.lemma.lookup

import org.lemma.browser.lookups.RecipeRuntime
import java.util.concurrent.CompletableFuture

/** The installed Kit registry supplies recipe definitions. Core only selects an approved recipe ID. */
class KitLookups(private val runtime: RecipeRuntime) : LookupWindow.Recipes {
    override fun read(recipeId: String, arguments: Map<String, String>): CompletableFuture<String> {
        val session = runtime.session(recipeId)
        val extraction = try {
            session.open(arguments)
        } catch (failure: RuntimeException) {
            session.close()
            throw failure
        }
        val result = extraction.thenApply { page ->
            page.publicText ?: page.rows.asSequence()
                .flatMap { row -> row.values.asSequence() }
                .filter { value -> value !in page.links }
                .joinToString(separator = "\n")
        }
        result.whenComplete { _, _ -> session.close() }
        return result
    }
}
