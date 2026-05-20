package com.rag.app.service.impl;

import com.rag.app.dto.UserDTO;
import com.rag.app.model.User;
import com.rag.app.model.enums.AuthProvider;
import com.rag.app.exceptions.BadRequestException;
import com.rag.app.exceptions.ResourceNotFoundException;
import com.rag.app.mapper.RoleMapper;
import com.rag.app.mapper.UserMapper;
import com.rag.app.repository.UserRepository;
import com.rag.app.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private final UserRepository userRepository;

    private final UserMapper userMapper;

    private final PasswordEncoder passwordEncoder;

    @Override
    public UserDTO createUser(UserDTO userDTO) {

        if (userDTO.getEmail() == null || userDTO.getEmail().isBlank()) {
            throw new BadRequestException("Email is Required");
        }

        if (userDTO.getPassword() == null || userDTO.getPassword().isBlank()) {
            throw new BadRequestException("Password is Required");
        }

        if (userRepository.existsByEmail(userDTO.getEmail())) {
            throw new BadRequestException("Email Already Exists");
        }

        User user = userMapper.toEntity(userDTO);
        user.setProvider(userDTO.getProvider() != null ? userDTO.getProvider() : AuthProvider.LOCAL);

        User savedUser = userRepository.save(user);
        return userMapper.toDTO(savedUser);
    }

    @Override
    public List<UserDTO> getAllUsers() {

        return userRepository.findAll()
                .stream()
                .map(userMapper::toDTO)
                .toList();
    }

    @Override
    public UserDTO getUserById(Long id) {

        User existingUser = userRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("User Not Found"));
        return userMapper.toDTO(existingUser);
    }

    @Override
    public UserDTO getUserByEmail(String email) {

        User existingUser = userRepository.findByEmail(email).orElseThrow(() -> new BadCredentialsException("Invalid Credentials"));
        return userMapper.toDTO(existingUser);
    }

    @Override
    public UserDTO updateUser(UserDTO userDTO, Long id) {

        User existingUser = userRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("User Not Found"));
        existingUser.setName(userDTO.getName());
        existingUser.setEmail(userDTO.getEmail());
        existingUser.setPassword(passwordEncoder.encode(userDTO.getPassword()));
        existingUser.setEnable(userDTO.isEnable());
        existingUser.setProvider(userDTO.getProvider() != null ? userDTO.getProvider() : AuthProvider.LOCAL);
        if (userDTO.getRoles() != null) {
            existingUser.setRoles(
                    userDTO.getRoles()
                            .stream()
                            .map(RoleMapper::toEntity)
                            .collect(Collectors.toSet())
            );
        }


        User savedUser = userRepository.save(existingUser);
        return userMapper.toDTO(savedUser);
    }

    @Override
    public String deleteUser(Long id) {

        User user = userRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("User not found"));
        userRepository.delete(user);

        return "User deleted successfully";
    }
}
