/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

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
