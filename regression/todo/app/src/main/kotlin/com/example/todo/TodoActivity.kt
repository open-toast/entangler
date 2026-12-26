package com.example.todo

import android.app.Activity
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import com.example.todo.core.TodoList

/** Shows the list, adds what is typed, and ticks a task off when it is tapped. */
class TodoActivity : Activity() {
    private val list = TodoList()
    private val formatter = TaskFormatter()
    private lateinit var adapter: ArrayAdapter<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1)
        val input = EditText(this)
        input.setSingleLine()
        input.imeOptions = EditorInfo.IME_ACTION_DONE
        input.setOnEditorActionListener { view, _, _ ->
            list.add(view.text.toString())
            view.text = ""
            show()
            true
        }
        val tasks = ListView(this)
        tasks.adapter = adapter
        tasks.setOnItemClickListener { _, _, position, _ ->
            list.toggle(list.all()[position].id)
            show()
        }
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.addView(input)
        column.addView(tasks)
        setContentView(column)
        show()
    }

    private fun show() {
        adapter.clear()
        adapter.addAll(list.all().map(formatter::line))
        title = formatter.heading(list.remaining())
    }
}
