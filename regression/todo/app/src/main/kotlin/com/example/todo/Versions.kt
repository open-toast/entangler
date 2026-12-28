package com.example.todo

import android.os.Build

/** Whether the platform has the time classes that came with version 26. */
fun modern(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
