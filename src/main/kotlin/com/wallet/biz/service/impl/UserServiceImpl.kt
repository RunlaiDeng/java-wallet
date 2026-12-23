package com.wallet.biz.service.impl

import com.wallet.biz.service.UserService
import com.wallet.entity.domain.QUser
import com.wallet.entity.domain.User
import com.wallet.repository.UserRepository
import org.springframework.stereotype.Service
import org.springframework.beans.factory.annotation.Autowired

@Service
class UserServiceImpl: UserService {

    override fun getById(id:Long): User? {
        return userRepository.findById(id).orElse(null)
    }

    override fun save(user: User): User {
        return userRepository.saveAndFlush(user)
    }

    override fun getByName(name: String): User? {
        if (name.isBlank() || name.length > 255) return null
        val pre = QUser.user.name.eq(name)
        // SQL collations can fold case, accents and trailing spaces. Login
        // identity must use the exact stored string and be unambiguous.
        return userRepository.findAll(pre).filter { it.name == name }.singleOrNull()
    }

    override fun getByToken(token: String): User? {
        // A comma is also ambiguous after HTTP intermediaries coalesce fields.
        if (token.length !in 1..255 || token.any { it.isWhitespace() || it.isISOControl() || it == ',' }) return null
        val pre = QUser.user.accessToken.eq(token)
        // The database lookup supplies candidates, not authentication. Exact
        // duplicate bearer tokens must not pick an arbitrary operator/role.
        return userRepository.findAll(pre).filter { it.accessToken == token }.singleOrNull()
    }

    @Autowired lateinit var userRepository: UserRepository
}
