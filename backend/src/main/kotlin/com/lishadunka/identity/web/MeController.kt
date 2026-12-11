package com.lishadunka.identity.web

import com.lishadunka.identity.AccountService
import com.lishadunka.identity.AccountSummary
import com.lishadunka.identity.Actor
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/me")
class MeController(private val accounts: AccountService) {

    @GetMapping
    fun me(actor: Actor): AccountSummary = accounts.summary(actor.accountId)
}
