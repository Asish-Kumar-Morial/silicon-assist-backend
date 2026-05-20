package com.rag.app.service;

import com.rag.app.dto.UserDTO;

import java.util.List;

public interface UserService {

    UserDTO createUser (UserDTO userDTO);

    List<UserDTO> getAllUsers ();

    UserDTO getUserById (Long id);

    UserDTO getUserByEmail (String email);

    UserDTO updateUser (UserDTO userDTO, Long id);

    String deleteUser (Long id);
}
