package com.guicang.nas.module.favorite;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.guicang.nas.common.BizException;
import com.guicang.nas.common.ResultCodes;
import com.guicang.nas.common.security.AuthenticatedUser;
import com.guicang.nas.common.security.CurrentUserContext;
import com.guicang.nas.infra.storage.StorageService;
import com.guicang.nas.module.favorite.dto.FavoriteVO;
import com.guicang.nas.module.file.DirPerm;
import com.guicang.nas.module.file.DirPermissionService;
import java.nio.file.Files;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/** 文件收藏服务实现。 */
@Service
public class FavoriteServiceImpl implements FavoriteService {

  private final FavoriteMapper favoriteMapper;
  private final StorageService storageService;
  private final DirPermissionService dirPermissionService;

  public FavoriteServiceImpl(
      FavoriteMapper favoriteMapper,
      StorageService storageService,
      DirPermissionService dirPermissionService) {
    this.favoriteMapper = favoriteMapper;
    this.storageService = storageService;
    this.dirPermissionService = dirPermissionService;
  }

  @Override
  public void add(String path) {
    AuthenticatedUser user = requireUser();
    if (path == null || path.isBlank() || !Files.exists(storageService.resolveFile(path))) {
      throw new BizException("收藏对象不存在: " + path);
    }
    // 仅允许收藏当前用户可读的路径，防越权收藏他人私有文件
    dirPermissionService.check(user.username(), authorities(), path, DirPerm.READ);
    Favorite existing = favoriteMapper.selectOne(
        new LambdaQueryWrapper<Favorite>()
            .eq(Favorite::getPath, path)
            .eq(Favorite::getUsername, user.username()));
    if (existing != null) {
      return;
    }
    Favorite f = new Favorite();
    f.setPath(path);
    f.setUsername(user.username());
    f.setCreatedAt(System.currentTimeMillis());
    favoriteMapper.insert(f);
  }

  @Override
  public void remove(String path) {
    AuthenticatedUser user = requireUser();
    favoriteMapper.delete(
        new LambdaQueryWrapper<Favorite>()
            .eq(Favorite::getPath, path)
            .eq(Favorite::getUsername, user.username()));
  }

  @Override
  public List<FavoriteVO> list() {
    AuthenticatedUser user = requireUser();
    return favoriteMapper.selectList(
        new LambdaQueryWrapper<Favorite>()
            .eq(Favorite::getUsername, user.username())
            .orderByDesc(Favorite::getCreatedAt))
        .stream()
        .map(f -> {
          String name = f.getPath().contains("/")
              ? f.getPath().substring(f.getPath().lastIndexOf('/') + 1)
              : f.getPath();
          return new FavoriteVO(f.getPath(), name, f.getCreatedAt());
        })
        .toList();
  }

  @Override
  public boolean isFavorite(String path) {
    AuthenticatedUser user = requireUser();
    return favoriteMapper.selectCount(
        new LambdaQueryWrapper<Favorite>()
            .eq(Favorite::getPath, path)
            .eq(Favorite::getUsername, user.username())) > 0;
  }

  private AuthenticatedUser requireUser() {
    return CurrentUserContext.currentUser()
        .orElseThrow(() -> new BizException(ResultCodes.UNAUTHORIZED, "未登录或登录已过期"));
  }

  /** 当前登录用户的角色/权限码列表。 */
  private List<String> authorities() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null) {
      return List.of();
    }
    return authentication.getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .toList();
  }
}
