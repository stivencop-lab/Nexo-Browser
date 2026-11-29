package com.nexo.browser

import okhttp3.OkHttpClient

/**
 * Base común de los clientes HTTP propios de Nexo (actualizador, IA, traductor, subtítulos,
 * iconos, listas de PhantomShield…). Antes cada servicio creaba su `OkHttpClient` desde cero,
 * cada uno con su propio pool de conexiones, hilos de despacho y limpieza.
 *
 * Cada servicio sigue fijando sus tiempos de espera, DNS, cookies, redirecciones e
 * interceptores con [newBuilder]; OkHttp solo reutiliza una conexión entre clientes cuya
 * configuración de red (DNS, proxy, TLS) coincide, así que las reglas de privacidad de cada
 * uno se mantienen.
 */
internal object NexoHttp {
    private val base: OkHttpClient by lazy { OkHttpClient.Builder().build() }

    fun newBuilder(): OkHttpClient.Builder = base.newBuilder()
}
