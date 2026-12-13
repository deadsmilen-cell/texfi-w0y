package com.texfi.w0y.bridge

/**
 * Контракт launcher ↔ w0y: копия W0yBridge из лаунчера.
 *
 * Менять деструктивно нельзя: только добавлять и поднимать MINOR,
 * лаунчер принимает клиента с тем же MAJOR и большим MINOR.
 */
object W0yBridge {
    const val PKG = "com.texfi.w0y"
    const val ACTION = "com.texfi.w0y.action.BRIDGE"
    const val PERMISSION = "com.texfi.w0y.permission.BRIDGE"
    const val CONTRACT_VERSION = 100

    // launcher → client
    const val MSG_HELLO = 1
    const val MSG_SUBSCRIBE = 2
    const val MSG_UNSUBSCRIBE = 3
    const val MSG_PLAY_PAUSE = 4
    const val MSG_NEXT = 5
    const val MSG_PREV = 6
    const val MSG_PLAY_TRACK = 7
    const val MSG_SEARCH = 8
    const val MSG_RECENT = 9
    const val MSG_MOOD = 10
    const val MSG_PING = 11
    const val MSG_GET_STATE = 12

    // client → launcher
    const val CB_VERSION = 100
    const val CB_STATE = 101
    const val CB_TRACK = 102
    const val CB_QUEUE = 103
    const val CB_SEARCH = 104
    const val CB_ERROR = 105
    const val CB_PONG = 106

    const val ERR_UNKNOWN_CMD = 1
    const val ERR_BAD_REQUEST = 2
    const val ERR_NOT_READY = 3
    const val ERR_RATE_LIMITED = 4

    /** Сколько треков очереди в одном чанке: binder не примет всё сразу. */
    const val QUEUE_CHUNK = 50
}
