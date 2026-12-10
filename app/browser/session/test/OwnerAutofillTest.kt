package io.github.mymayankyadav.lemma.browser.session.autofilltest

// Android supplies the dataset for the ID advertised in the virtual structure.
// Keep the platform boundary observable while exercising the installed DriveGeckoView methods.
internal class AutofillValue
internal class SparseArray<T>(capacity: Int = 1) {
    private val values = LinkedHashMap<Int, T>(capacity)
    fun put(id: Int, value: T) { values[id] = value }
    operator fun get(id: Int) = values[id]
    fun keyAt(index: Int) = values.keys.elementAt(index)
    fun size() = values.size
}
internal class ViewStructure {
    var virtualId: Int? = null
    val children = mutableListOf<ViewStructure>()
    fun setAutofillId(parent: Int, id: Int? = null) { virtualId = id }
    fun setId(id: Int, pkg: String?, type: String?, name: String?) {}
    fun setChildCount(count: Int) { children.clear(); repeat(count) { children.add(ViewStructure()) } }
    fun newChild(index: Int) = children[index]
}
internal object Autofill {
    enum class Hint { PASSWORD }
    class Node(val hint: Hint = Hint.PASSWORD)
    class Data(val id: Int)
    class Session {
        val focused = Node()
        val focusedData = Data(17)
        fun fillViewStructure(field: Node, view: GeckoView, child: ViewStructure, flags: Int) {
            child.setAutofillId(view.autofillId, focusedData.id)
        }
    }
}
internal class Tab(val autofillSession: Autofill.Session)
internal open class GeckoView {
    val session = Tab(Autofill.Session())
    val autofillId = 5
    val accepted = mutableListOf<AutofillValue>()
    open fun onProvideAutofillVirtualStructure(structure: ViewStructure, flags: Int) {
        structure.setChildCount(1)
        session.autofillSession.run { fillViewStructure(focused, this@GeckoView, structure.newChild(0), flags) }
    }
    open fun autofill(values: SparseArray<AutofillValue>) {
        values[session.autofillSession.focusedData.id]?.let(accepted::add)
    }
}
internal fun main() {
    val view = DriveGeckoView()
    val source = view.session.autofillSession
    val native = source.focusedData.id
    fun advertised() = ViewStructure().also { view.onProvideAutofillVirtualStructure(it, 0) }.children.single().virtualId!!
    fun deliver(id: Int, value: AutofillValue) = view.autofill(SparseArray<AutofillValue>().apply { put(id, value) })
    val delayed = AutofillValue()
    val owner = AutofillValue()
    view.secureAutofillOnly = true
    val retired = view.armSecureAutofill(source, native) { error("Retired dataset was submitted") }
    val retiredId = advertised()
    retired.close()
    view.secureAutofillOnly = false
    val ownerId = advertised()
    deliver(retiredId, delayed)
    deliver(ownerId, owner)
    check(view.accepted == listOf(owner)) { "Fresh owner fill of the retained field was lost or a late dataset landed" }

    view.secureAutofillOnly = true
    view.armSecureAutofill(source, native) { apply -> check(apply()) }.use {
        val newId = advertised()
        deliver(retiredId, delayed)
        deliver(ownerId, owner)
        check(view.accepted == listOf(owner))
        val fresh = AutofillValue()
        deliver(newId, fresh)
        deliver(newId, delayed)
        check(view.accepted == listOf(owner, fresh))
    }
    println("AB34_OWNER_AUTOFILL_PASS")
}
