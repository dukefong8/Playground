{-# LANGUAGE GHC2024           #-}
{-# LANGUAGE OverloadedStrings #-}

-- | Root application: the shared landing page plus the sub stacks side by
-- side — home routes ('Home.Route'), the ihp-router stack under @\/app@
-- ('Todo.Controller'), the servant record API under @\/servant@ ('Todo.Servant'),
-- and one embedded-asset application for every sub-app under @\/static@.
module Site
  ( app
  ) where

import Network.Wai (Application, pathInfo)

import Service.Hasql
import Embedded (staticApp)
import Home.Route (homeApp, notFoundResponse)
import Todo.Controller (ihpApp)
import Todo.Servant (servantApp)

app :: Pool -> Application
app pool req respond = case pathInfo req of
  [] -> homeApp req respond
  ["404"] -> homeApp req respond
  -- Assets are not routed per feature: one application serves every sub-app's,
  -- keyed by path under the site root. The trie serves the @/app@ todos.
  "static" : _ -> staticApp req respond
  "app" : _ -> ihpApp pool req respond
  "servant" : _ -> servantApp pool req respond
  _ -> respond notFoundResponse
